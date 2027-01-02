# 版本说明与贡献者

[版本记录](../../CHANGELOG.md)分为未发布说明和公开版本。工程 POM 的 SNAPSHOT 版本、本机 JAR 的 SHA-256、受管发布目录标识、公开仓的 Git 标签各有用途。公开版只能从对应的公开历史追溯。

## 日常候选

1. 编辑[待发布说明](unreleased.md)。分别写新功能、修复、兼容与迁移、限制。面向使用者说明行为变化，不贴私有提交标题、内部路径或邮箱。
2. 在独立的主线候选检出中设置 `GATEWAY_CHANGELOG_BASE` 为上一版本对应的提交摘要。执行 `python3.12 -B -m scripts.contracts.changelog --local` 在 `target/quality/release-notes.md` 生成本机草稿。省略基线时统计全部可达历史，草稿会标明范围。不要把这个文件同步到公开仓。
3. `python3.12 -B -m scripts.quality release` 在完整回归通过后自动生成草稿，并将其摘要和 JAR、源树、测试结果一起写入验收记录。删除或改写草稿会导致复核失败。`verify` 只读复核，不能替代交付前的全量验证。

## 公开版本

[逐版说明](highlights.json)按标签保存已核对的 `feature`、`fix` 和 `migration`。只写该版本确有的变化。生成器自动关联标签、对应提交和贡献者，未核对的字段不推测。公开前以该标签的源码与发行说明核对。
从有完整标签历史的[专用公开副本](https://github.com/lovezhl456-sys/mjsip-media-gateway)读取，指定实际检出目录。生成器核对来源、首版根提交和逐版祖先关系，仅纳入日期格式的公开版本标签。提交类型按 feat、fix、docs、test 等前缀分组。贡献者来自非合并提交的作者和 Co-authored-by，使用显示名，不输出邮箱。署名含特殊字符时先核对映射。

```bash
python3.12 -B -m scripts.contracts.changelog --from-public "$PUBLIC_CHECKOUT" --write
python3.12 -B docs/check_docs.py
```

`--write` 更新[公开索引](public.json)、[版本记录](../../CHANGELOG.md)和[控制台版本页](../../console/guides/releases.js)。省略 `--from-public` 时按已登记的公开索引和待发布说明离线生成。省略 `--write` 只检查差异。

[版本草稿工作流](../../.github/workflows/release-draft.yml)仅在专用公开仓可运行。收到版本标签或手动运行时生成供维护者核对的文件，不创建 Release、不更新标签、不回写分支。发布前核对本次标签对应的说明、已知限制和迁移办法，发布后用上面的命令更新本地记录。

## 网站版本与回退

完整验收会用与 `stage-site.mjs` 相同的[静态目录白名单](../../console/tools/site-files.json)生成 `target/quality/console.zip` 和 `console.json`，在新目录解包后逐文件比对。包只含站点业务文件。`archive`、录音、Nginx 代理、状态、操作票、测试程序和模型配置始终单独保存。干净检出的 `verified.json` 中 `site` 是 `console.json` 的 SHA-256。清单把网页、源树、目标 JAR 和生成的 API 资料绑定在一起，重新打包不使用文件时间或本机目录。

1. 更新前保留当前网页包、清单、验收记录、后端版本号和上一版 JAR。工作区含未合并界面时，要单独为实际上线的静态目录生成快照，记录有差异的文件及浏览器检查。干净检出的清单仅证明提交内的版本。
2. 用 `python3.12 -B -m scripts.quality verify` 只读核对目标检出。从同一批已核对的制品中取得站点编号，将包恢复到一个不存在的目录。解包不会接管日常站点。

```bash
python3.12 -B -m scripts.quality.site --bundle "$BUNDLE" --id "$SITE_ID" --output "$NEW_SITE"
```

3. 网页回退仅替换静态文件。先核对当前文件与上次安装的清单，并保留合成归档。接口资料摘要不一致时，用匹配的临时进程重跑登录前可读页面、控制台、播放器、编辑器和拨测合同。未验证的跨版本组合不要在生产环境试写。
4. 后端回退沿用受管程序的已验证版本，先等空闲，保留当前网站和评测指针。确认发布号、JAR 摘要、接听状态和自检，再核对控制台。只有验证过的组合才支持单侧切换。
