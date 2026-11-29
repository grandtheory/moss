package io.github.grandtheory.moss.adapter.postgres;

/** 数据库连接参数；密码只从参数/环境来，不写日志。 */
public record PostgresSettings(String jdbcUrl, String user, String password, int poolSize) {

    public PostgresSettings {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("jdbcUrl 必须是 jdbc:postgresql: 开头");
        }
        String lower = jdbcUrl.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("password=") || lower.matches("(?s).*//[^/]*:[^/]*@.*")) {
            throw new IllegalArgumentException(
                    "jdbcUrl 不能携带凭据；请用 user/password 参数或环境变量");
        }
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("数据库 user 不能为空");
        }
        if (password == null) {
            throw new IllegalArgumentException("数据库 password 不能为 null");
        }
        if (poolSize <= 0) {
            throw new IllegalArgumentException("连接池大小必须大于 0");
        }
    }

    @Override
    public String toString() {
        return "PostgresSettings[jdbcUrl=" + jdbcUrl + ", user=" + user
                + ", password=***, poolSize=" + poolSize + "]";
    }
}
