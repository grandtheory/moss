package io.github.grandtheory.moss.adapter.filesystem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * profile overlay 的 {@code cordis.patch.yml} 三方合并。
 *
 * <p>共享 profile 的 patch 文件在发版时更新，Principal 的副本会被 DSH 设置页
 * 重写。这里按顶层条目（{@code - id: ...}，以及 {@code - insert:} 下的嵌套
 * {@code - id: ...} 条目）比较基线与用户副本：用户改过的条目保留，其余条目
 * 跟随共享 profile，避免升级丢失 Principal 自己的设置，也避免旧条目冻结。
 * 只按文本行块合并，不解析 YAML 语义。共享版本未变时原样保留用户副本；共享
 * 升级时按共享顺序输出、条目外注释以共享为准（用户改过的条目内容保留）。条目
 * 开头的注释不参与比较（DSH 在删除条目时会把注释移到下一条），块内文本按原样
 * 比较；仅支持块式 id/insert 条目与单个 insert 块，其他写法 fail-closed。
 */
final class CordisPatchMerge {

    private static final String INSERT_PREFIX = "insert:";

    private CordisPatchMerge() {
    }

    static void validateShared(String shared) {
        Parsed sharedParsed = Parsed.parse(shared);
        if (sharedParsed.order.isEmpty() && !isEmptyArray(shared)) {
            throw new IllegalStateException("共享 profile 的 cordis.patch.yml 无法按条目解析");
        }
    }

    static String merge(String base, String user, String shared) {
        Parsed baseParsed = Parsed.parse(base);
        Parsed userParsed = Parsed.parse(user);
        Parsed sharedParsed = Parsed.parse(shared);

        if (userParsed.order.isEmpty() && !isEmptyPatch(user)) {
            throw new IllegalStateException(
                    "profile 的 cordis.patch.yml 无法按条目解析；删除该 overlay 目录后由 provision 重建");
        }
        if (sharedParsed.order.isEmpty()) {
            if (!isEmptyArray(shared)) {
                throw new IllegalStateException("共享 profile 的 cordis.patch.yml 无法按条目解析");
            }
            return shared;
        }
        if (userParsed.order.isEmpty()) {
            // 空的/纯注释/[] 用户副本不能当作“删除全部条目”，否则会写出空文件。
            return shared;
        }
        if (sameParsed(sharedParsed, baseParsed)) {
            return user;
        }
        if (sameParsed(baseParsed, userParsed)) {
            return shared;
        }

        LinkedHashMap<String, List<String>> resolved = new LinkedHashMap<>();
        for (String key : sharedParsed.order) {
            List<String> sharedLines = sharedParsed.blocks.get(key).lines;
            Block userBlock = userParsed.blocks.get(key);
            Block baseBlock = baseParsed.blocks.get(key);
            if (userBlock == null) {
                // 用户删掉了条目：基线里本来有就尊重删除；共享新出现的才补进去。
                if (baseBlock == null) {
                    resolved.put(key, sharedLines);
                }
                continue;
            }
            if (baseBlock == null) {
                // 基线里没有这个条目：用户副本可能是自己加的 override，也可能
                // 与共享恰好相同；保留用户块，不静默覆盖。
                resolved.put(key, sameBlock(userBlock, sharedParsed.blocks.get(key))
                        ? sharedLines
                        : reindentUserBlock(userBlock, userParsed, sharedParsed));
            } else if (!sameBlock(userBlock, baseBlock)) {
                resolved.put(key, reindentUserBlock(userBlock, userParsed, sharedParsed));
            } else {
                resolved.put(key, sharedLines);
            }
        }

        List<String> userOnlyNested = new ArrayList<>();
        for (String key : userParsed.order) {
            if (sharedParsed.blocks.containsKey(key)) {
                continue;
            }
            Block userBlock = userParsed.blocks.get(key);
            Block baseBlock = baseParsed.blocks.get(key);
            if (baseBlock != null && sameBlock(userBlock, baseBlock)) {
                // 共享 profile 删掉的条目，用户没改过，不再保留。
                continue;
            }
            if (key.startsWith(INSERT_PREFIX)) {
                userOnlyNested.add(key);
            } else {
                resolved.put(key, userBlock.lines);
            }
        }
        if (!userOnlyNested.isEmpty()) {
            LinkedHashMap<String, List<String>> reordered = new LinkedHashMap<>();
            int lastSharedNested = -1;
            int index = 0;
            for (String key : resolved.keySet()) {
                if (key.startsWith(INSERT_PREFIX) && sharedParsed.blocks.containsKey(key)) {
                    lastSharedNested = index;
                }
                index++;
            }
            index = 0;
            for (var entry : resolved.entrySet()) {
                reordered.put(entry.getKey(), entry.getValue());
                if (index == lastSharedNested) {
                    for (String extra : userOnlyNested) {
                        reordered.put(extra, reindentUserBlock(
                                userParsed.blocks.get(extra), userParsed, sharedParsed));
                    }
                }
                index++;
            }
            if (lastSharedNested < 0) {
                for (String extra : userOnlyNested) {
                    reordered.put(extra, reindentUserBlock(
                            userParsed.blocks.get(extra), userParsed, sharedParsed));
                }
            }
            resolved = reordered;
        }

        String insertHeader = sharedParsed.insertHeader != null
                ? sharedParsed.insertHeader : userParsed.insertHeader;
        StringBuilder out = new StringBuilder();
        boolean insertHeaderEmitted = false;
        for (var entry : resolved.entrySet()) {
            if (entry.getKey().startsWith(INSERT_PREFIX) && !insertHeaderEmitted) {
                if (insertHeader != null) {
                    out.append(insertHeader);
                }
                insertHeaderEmitted = true;
            }
            for (String line : entry.getValue()) {
                out.append(line).append('\n');
            }
        }
        return out.isEmpty() ? shared : out.toString();
    }

    private static List<String> reindentUserBlock(
            Block block, Parsed userParsed, Parsed sharedParsed) {
        Block target = sharedParsed.blocks.get(block.key);
        String from = block.indent;
        String to = target != null ? target.indent : sharedParsed.insertIndent;
        if (!block.key.startsWith(INSERT_PREFIX) || from == null || to == null
                || from.equals(to)) {
            return block.lines;
        }
        List<String> reindented = new ArrayList<>(block.lines.size());
        for (String line : block.lines) {
            if (line.startsWith(from)) {
                reindented.add(to + line.substring(from.length()));
            } else {
                reindented.add(line);
            }
        }
        return reindented;
    }

    private static boolean sameParsed(Parsed left, Parsed right) {
        if (!left.order.equals(right.order)) {
            return false;
        }
        for (String key : left.order) {
            if (!sameBlock(left.blocks.get(key), right.blocks.get(key))) {
                return false;
            }
        }
        return true;
    }

    /** 用户副本会不会是有意清空（空文件、纯注释或空序列 `[]`）。 */
    private static boolean isEmptyPatch(String content) {
        return isBlankOrComments(content) || isEmptyArray(content);
    }

    private static boolean isEmptyArray(String content) {
        StringBuilder rest = new StringBuilder();
        for (String line : normalizeEndings(content).split("\n", -1)) {
            String stripped = line.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            int comment = stripped.indexOf(" #");
            if (comment >= 0) {
                stripped = stripped.substring(0, comment).strip();
            }
            if (stripped.equals("---") || stripped.equals("...")) {
                continue;
            }
            rest.append(stripped);
        }
        return rest.toString().replaceAll("\\s+", "").equals("[]");
    }

    private static boolean isBlankOrComments(String content) {
        for (String line : normalizeEndings(content).split("\n", -1)) {
            String stripped = line.strip();
            if (!stripped.isEmpty() && !stripped.startsWith("#")) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeEndings(String content) {
        return content.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static boolean sameBlock(Block left, Block right) {
        return contentLines(left).equals(contentLines(right));
    }

    /**
     * 比较块内容：跳过条目行之前的前导注释/空行（DSH 删除上一条时会把注释
     * 移到下一条），保留条目本身及其后的所有行（含块标量里的空行与缩进），
     * 只裁掉末尾空行与属于下一条的注释。
     */
    private static List<String> contentLines(Block block) {
        List<String> lines = new ArrayList<>();
        String indent = block.indent;
        for (String line : block.lines.subList(block.contentStart, block.lines.size())) {
            if (!indent.isEmpty() && line.startsWith(indent)) {
                lines.add(line.substring(indent.length()));
            } else {
                lines.add(line);
            }
        }
        while (!lines.isEmpty()) {
            String last = lines.get(lines.size() - 1);
            if (last.isBlank() || last.startsWith("#")) {
                lines.remove(lines.size() - 1);
            } else {
                break;
            }
        }
        return lines;
    }

    private static final class Block {
        final String key;
        final List<String> lines;
        final int contentStart;
        final String indent;

        Block(String key, List<String> lines, int contentStart, String indent) {
            this.key = key;
            this.lines = lines;
            this.contentStart = contentStart;
            this.indent = indent;
        }
    }

    private static final class Parsed {
        final LinkedHashMap<String, Block> blocks = new LinkedHashMap<>();
        final List<String> order = new ArrayList<>();
        String insertHeader;
        String insertIndent;

        static Parsed parse(String content) {
            Parsed parsed = new Parsed();
            List<String> lines = new ArrayList<>();
            for (String line : normalizeEndings(content).split("\n", -1)) {
                lines.add(line);
            }
            if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
                lines.remove(lines.size() - 1);
            }
            for (List<String> raw : splitItems(lines, "")) {
                int itemIndex = itemLineIndex(raw, "");
                String item = raw.get(itemIndex).substring(2).stripLeading();
                if (item.startsWith("insert:")) {
                    if (parsed.insertHeader != null) {
                        throw new IllegalStateException(
                                "profile 的 cordis.patch.yml 含多个 insert 块，暂不支持合并；"
                                        + "删除该 overlay 目录后由 provision 重建");
                    }
                    List<String> header = new ArrayList<>(raw.subList(0, itemIndex + 1));
                    List<String> body = raw.subList(itemIndex + 1, raw.size());
                    String nestedIndent = detectIndent(body);
                    if (nestedIndent == null) {
                        throw new IllegalStateException(
                                "profile 的 cordis.patch.yml 的 insert 条目无法解析（仅支持块式列表）；"
                                        + "删除该 overlay 目录后由 provision 重建");
                    }
                    if (parsed.insertHeader == null) {
                        parsed.insertHeader = String.join("\n", header) + "\n";
                    }
                    if (parsed.insertIndent == null) {
                        parsed.insertIndent = nestedIndent;
                    }
                    for (List<String> nestedRaw : splitItems(body, nestedIndent)) {
                        int nestedIndex = itemLineIndex(nestedRaw, nestedIndent);
                        String nestedItem = nestedRaw.get(nestedIndex)
                                .substring(nestedIndent.length() + 2).stripLeading();
                        parsed.add(keyOf(nestedItem, INSERT_PREFIX),
                                nestedRaw, nestedIndex, nestedIndent);
                    }
                } else {
                    parsed.add(keyOf(item, ""), raw, itemIndex, "");
                }
            }
            return parsed;
        }

        void add(String key, List<String> lines, int contentStart, String indent) {
            String unique = key;
            int suffix = 2;
            while (blocks.containsKey(unique)) {
                unique = key + "#" + suffix++;
            }
            blocks.put(unique, new Block(unique, lines, contentStart, indent));
            order.add(unique);
        }

        private static String keyOf(String item, String prefix) {
            if (!item.startsWith("id:")) {
                throw new IllegalStateException(
                        "profile 的 cordis.patch.yml 条目无法按块式 id 解析: " + item.strip()
                                + "；删除该 overlay 目录后由 provision 重建");
            }
            String id = item.substring(3).strip();
            if (id.length() >= 2
                    && ((id.startsWith("'") && id.endsWith("'"))
                            || (id.startsWith("\"") && id.endsWith("\"")))) {
                id = id.substring(1, id.length() - 1);
            }
            return prefix + id;
        }

        /** 从 {@code - insert:} 的正文找出首个嵌套条目的实际缩进。 */
        private static String detectIndent(List<String> body) {
            for (String line : body) {
                int dash = line.indexOf("- ");
                if (dash > 0 && line.substring(0, dash).isBlank()) {
                    return line.substring(0, dash);
                }
            }
            return null;
        }

        /**
         * 以 {@code indent + "- "} 切分列表条目；两条目之间、缩进在条目层的注释
         * 与空行归下一条目，这样共享 profile 更新注释会随条目一起升级。
         */
        private static List<List<String>> splitItems(List<String> lines, String indent) {
            String marker = indent + "- ";
            List<List<String>> result = new ArrayList<>();
            List<String> pending = new ArrayList<>();
            List<String> current = null;
            for (String line : lines) {
                if (line.startsWith(marker)) {
                    if (current != null) {
                        while (!current.isEmpty()) {
                            String last = current.get(current.size() - 1);
                            if (last.isBlank() || last.startsWith(indent + "#")) {
                                pending.add(0, current.remove(current.size() - 1));
                            } else {
                                break;
                            }
                        }
                        result.add(current);
                    }
                    current = new ArrayList<>(pending);
                    pending.clear();
                    current.add(line);
                } else if (current == null) {
                    pending.add(line);
                } else {
                    current.add(line);
                }
            }
            if (current != null) {
                result.add(current);
            }
            return result;
        }

        private static int itemLineIndex(List<String> lines, String indent) {
            String marker = indent + "- ";
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith(marker)) {
                    return i;
                }
            }
            throw new IllegalStateException("条目块缺少列表行: " + lines);
        }
    }
}
