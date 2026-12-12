# moss-mobile-ui · vendored dsh-web-mobile

- 上游：<https://github.com/mexiaosqwq/dsh-web-mobile>
- 版本：`dsh-web-mobile@3.3.6`（npm tarball；tag `v3.3.6`，commit
  `1fcd21aea2ee10d07fd4a8aeee634c3a1cb5118e`）
- 许可：MIT（见 [`LICENSE`](LICENSE) 与 [`NOTICE`](NOTICE)）
- 本目录是**未修改的上游发行包**；Moss 的移动适配在
  [`../moss-workbench-client`](../moss-workbench-client) 里，不在这里。

## 保留

- `lib/`：运行时（Host 半部 `lib/index.js`，客户端半部 `lib/client.js`）
- `src/`：上游源码，便于审计与后续打补丁
- `locale/`：插件文案
- `package.json`：`dsh.client` / `exports` 元数据
- `cordis.patch.yml`：上游发行包自带的组合行（Moss profile 使用自己的行）
- `LICENSE`

## 裁剪

- `assets/`：上游截图与品牌素材，不需要进 Moss 仓
- `README.md`：上游说明（含赞助链接），不复制；以本文件与根 `NOTICE` 替代

## 本地改动

上游 `lib/`、`src/`、`locale/`、`package.json`、`cordis.patch.yml` 未改。
Moss 新增：

- `index.mjs`：profile 入口，re-export `./lib/index.js`；
- `NOTICE`：上游归属与版本；
- 本文件 `FORK.md`。

若上游补丁不可避免：

1. 在 <https://github.com/mexiaosqwq/dsh-web-mobile> 检出 tag `v3.3.6`；
2. 在 `src/` 里改，跑上游的 `npm run build`；
3. 用生成的 `lib/` 替换本目录的 `lib/`；
4. 在这里记录改动、原因、上游 PR/issue（如有）。

v22 不把上游构建链接进 CI：`lib/` 直接入库；只有打补丁时才需要重建。
