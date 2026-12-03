# Hitomi 中文源（Tachimanga）

给 Tachimanga 用的 Hitomi.la 扩展，基于公开的 Hitomi 接口重写，主要补了三件事：

- **标签中文翻译**：详情页的 `female:sole female` 会显示成「单女主」，数据来自
  [EhTagTranslation](https://github.com/EhTagTranslation/Database)（CC BY-NC-SA 3.0 CN），
  由 [Venera](https://github.com/venera-app/venera) 整理成 JSON。首次打开详情时从 jsDelivr
  拉取约 1MB，之后常驻内存；拉取失败就保持英文，不影响阅读。
- **可用的热度排序**：搜索页筛选里的「排序」支持 日期添加 / 日期发布 / 今日热门 / 本周热门 /
  本月热门 / 本年热门。标签搜索直接走服务端排好的 `popular/...nozomi`；纯文字搜索会从热门索引
  开头扫，凑够当前页就停，不会再把整份年榜读完。
- **中文筛选器**：系列、画师、角色、语言、类型全部中文化。

## 在 Tachimanga 里添加（支持自动更新）

1. **浏览 → 扩展 → 右上角 + → 添加仓库**
2. 粘贴（国内优先用 jsDelivr 镜像）：

   ```
   https://cdn.jsdelivr.net/gh/InkChecker/tachimanga-hitomi-zh@repo/index.min.json
   ```

   直连 GitHub 可用：

   ```
   https://raw.githubusercontent.com/InkChecker/tachimanga-hitomi-zh/repo/index.min.json
   ```

3. 刷新扩展列表，安装 **Hitomi.la**。以后仓库更新，扩展页面会出现「更新」按钮。

如果第一次装提示来源未知，在扩展上点盾牌图标信任一次即可。签名指纹写在
`repo.json` 里，扩展更新时必须保持同一把 key，否则要卸载重装。

## 手动安装

GitHub 仓库的 **Releases → latest** 里下载 `hitomi-zh.apk`，然后在
Tachimanga 的 **浏览 → 扩展 → + → 选择文件** 导入。

## 构建 / 更新

这个仓库是公开的，推送代码后 GitHub Actions 会自动：

- 编译签名 APK；
- 创建/更新 `latest` Release；
- 生成 `index.min.json` 并推送到 `repo` 分支（Tachimanga 的自动更新就靠它）。

版本号使用 `github.run_number` 自动递增，不需要手动改。

### 必须配置的两个 Secrets

在仓库 **Settings → Secrets and variables → Actions** 里添加：

| Secret | 值 |
|---|---|
| `SIGNING_KEYSTORE_B64` | `signing/repo.keystore` 的 Base64（`base64 -w0 signing/repo.keystore` 的输出） |
| `SIGNING_KEYSTORE_PASSWORD` | keystore 的密码 |

**签名 key 不进仓库**，只放在本地和 GitHub Secrets 里。丢了也没关系，但换 key 后老用户必须
卸载重装扩展。

### 本地构建

把 `repo.keystore` 放回 `signing/`，设置环境变量，然后：

```bash
export KEYSTORE_PASSWORD=<密码>
export KEYSTORE_ALIAS=hitomi
./gradlew :src-zh-hitomi:assembleRelease
```

产物在 `src/zh/hitomi/build/outputs/apk/release/`。

## 说明

- 源的语言标记为 `zh`，所以会出现在中文分类里；内容本身是多语言的，筛选器里可以选语言。
- 数据接口走 `ltn.gold-usergeneratedcontent.net`，不依赖主站是否被墙；图片走
  `a1/a2.gold-usergeneratedcontent.net` 和 `w1/w2...`。
- 这是个人自用扩展，不是 Tachimanga 或 Mihon 官方项目。18+，请遵守当地法律和站点条款。
- 标签翻译数据来自 EhTagTranslation，按其 CC BY-NC-SA 3.0 CN 许可使用，仅用于非商业用途。
