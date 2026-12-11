# LocalServerKt 端点一览

> 基础地址：`http://<serverIp>/`，同时提供 HTTPS：`https://<serverIp>:1145/`（同一进程、同一套路由）。除特别标注外均为 GET；「鉴权」列：`auth` = form 域（白名单 IP 放行），`control` = basic 域（白名单 IP 放行），`—` = 无。
>
> **拼地址一律用 `SERVER_IP`，只有协议跟着页面走**：主机名永远取 `/resources/config.js` 下发的网卡地址（服务按 IP 直连使用，从 localhost / 域名 / 反代进来时也不能用 `location.host` 拼，否则链接复制到别的设备就打不开）；协议按页面决定 —— https 页面用 `wss://` + `:1145`，否则 `ws://`。统一走 `lib/server-url.js` 的 `ServerUrl.ws(path)` / `ServerUrl.url(path)`，不要自己拼。服务端同时监听 80（明文）与 1145（HTTPS），https 页面上拼 `ws://` 会被浏览器当混合内容拦掉。
>
> HTTPS 用的证书是**启动时现签**的：`cert/emudhra-root-aaa.p12`（内嵌 CA）签出一张 SAN 覆盖当前内网 IP 的叶子证书，落到 jar 同目录的 `localserver-tls.p12`；换 IP 或临近过期会自动重签。这张 CA 在公网信任链里已被吊销，浏览器会报 `NET::ERR_CERT_REVOKED`，需要客户端自行信任该 CA（或手动忽略）。`-Dlocalserver.https=0` 可只开 HTTP，`-Dlocalserver.httpsPort=` / `-Dlocalserver.httpPort=` 改端口。

## Chat（聊天）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/chat` | auth | 跳转 `chat.html` 聊天页 |
| `/whoami` | auth | 当前客户端 IP 对应的用户名 |
| `/history` | auth | 群聊记录；`?targetuser=<user>` 私聊记录，`&date=yyyy-MM-dd` 指定日期 |
| `/conversations` | auth | `{today, names, last}`：侧边栏会话列表与各会话最后一条消息；**只回与当前用户相关的归档**（群聊日期档全部 + 私聊档只回自己参与的，别人的私聊连同 `last` 一起不返回 —— 否则会同时泄漏谁和谁在聊、又让前端给无关的人点亮红点）；`last` 每条为 `{time, by, at}`，`at` 是该条 @ 到的用户名数组（只回名字、不回正文），供侧边栏把红点升级成「@」胶囊 |
| `/message` | auth | WebSocket：聊天/私聊（`sendTo` 参数），图片 `ImageB64:` 前缀，2 分钟内可撤回；带 `reply:{name,time,text}` 表示回复某条消息（服务端把引用摘要截到 200 字后随消息落盘并广播）；`{"type":"report"}` 举报图片消息（见下方「图片举报」） |
| `/clients` | — | 当前在线 WS 客户端列表 |
| `/wsSever` | — | 纯文本服务信息（typo 路由，沿用） |
| `/img/{*}` | auth | 聊天图片（按文件名在 `cache/picture/<用户名>/` 各子目录 → `cache/picture/` 根 → `cache/album/<用户名>/` 与 `cache/album/review/` → 旧 `cache/` 根依次查找；图片被搬进相册后老消息不裂图） |
| `/pictures` | auth | 我的**表情包**列表（**只列自己 `cache/picture/<用户名>/` 下的**）：`?limit=`（默认 60，上限 200）→ `{dir,user,total,items:[{name,ref,size,mtime}]}`，按修改时间倒序；聊天页图片面板与相册页的「从表情包收录」都用它。相册页会带 `?ct=<WS 令牌>`（见 `/album/ws`），走本机反代进来的客户端只有这样才看得见自己的表情包；聊天页不带就按源地址推导。表情包**只能从相册移入**（`/album/toSticker`）—— 聊天页的「本地选取」已下线，新图走相册上传 + 审核 |
| `/savePicture`（POST） | auth | 保存图片：JSON `{"data":"data:image/...;base64,..."}` → 落 `cache/album/review/`（**审核区**，按内容哈希去重，归属人取当前 IP 的用户名）；已在本人相册里的图直接回 `approved:true` 不重审，被拉黑的回 403。全屏查看器的「保存」与「裁剪并保存」共用此端点，返回 `{ok,ref,name,dir,user,existed,approved,pending}` |
| `/deletePicture`（POST） | auth | 删除我的**表情包**：JSON `{"name":"<sha256>.<ext>"}` → 只删 `cache/picture/<当前 IP 的用户名>/` 里的那一份（同一内容别人也存过则互不影响）；名字不合法 400、文件不存在 404；返回 `{ok,name,user}`，删失败时带 `error`。聊天页「缓存图片」面板的「删除」用 |
| `/members` | auth | `{me, names}`：`names` 是全部已登记用户名（排序去重），供聊天页 @ 补全与 `@名字` 高亮。**只回名字不回 IP** |
| `/avatars` | auth | `{me, items}`：`me` 是当前 IP 的用户名，`items` 是全站「用户名 → 图片地址」表，供聊天页按 `msg.name` 配头像 |
| `/avatar` | auth | 直接回**我自己**头像的图片字节（用户名按源地址推导，与 `/setAvatar` 同一套）：`Content-Type` 是图片本身，`Cache-Control: public, max-age=60`；未设置头像 / 图已被删 / 记录损坏一律 404。服务端不合成默认首字头像，回退由调用方自己画 |
| `/setAvatar`（POST） | auth | JSON `{"name":"<sha256>.<ext>"}`：把图库里的某张图设为头像（**只存引用不复制字节**）；名字不合法 400，图不在自己目录里 404；**GIF 不受支持**，`.gif` 一律 400 并在错误信息里点明原因（名字合法、图也在库里，只是头像位太小，动图看不清还白解码）；返回 `{ok,user,ref}` |
| `/deleteAvatar`（POST） | auth | 恢复默认头像（首字 + 按名字取色），返回 `{ok,user}` |
| `/migrateImages` | control | 聊天记录图片消息迁移（`ImageB64:` → `ImageRef:`） |
| `/migratePictures` | control | 图片目录迁移（旧 `cache/<sha256>.<ext>` → `cache/picture/`） |
| `/mute` | auth | 我自己的禁言状态 `{muted, until, reason, left}`；`left` 是服务端算好的剩余时长文案，客户端时钟不准也不影响 |

## Album（相册）

| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/album` | auth | 跳转 `album.html` 相册页（顶栏「🖼 相册」入口） |
| `/album/list?page=&size=` | auth | 我的相册 + 我提交的待审图：`{page,size,total,pages,dir,items:[{user,name,ref,size,mtime,pending}]}` |
| `/album/upload`（POST） | auth | JSON `{"data":"data:image/...;base64,..."}` → 提交审核（≤10MB，mime 白名单同上）；返回 `{ok,name,ref,dir,existed,approved,pending,message}` |
| `/album/delete`（POST） | auth | JSON `{"name"}` → 删自己相册里那一份（待审图走 `/album/cancel`） |
| `/album/cancel`（POST） | auth | JSON `{"name"}` → 撤回自己提交的待审图；同一张图别人也提交过时只把自己从归属名单里去掉 |
| `/album/toSticker`（POST） | auth | JSON `{"name"}` → 相册图**复制**进表情包 `cache/picture/<我>/`（相册那份保留） |
| `/album/fromSticker`（POST） | auth | JSON `{"name"}` → 表情包图**复制**进审核区等审核（表情包那份保留） |
| `/album/img/{user}/{name}` | auth | 相册图：自己的目录 + control 可看全部；审核区用伪用户名 `review`，只有提交者与 control 能看。带一年 `immutable` |
| `/album/whoami` | auth | `{control, me}`：页面据此显示「审核 / 全部用户」标签。**挂 auth 不挂 control** —— 这是页面启动的第一个请求，普通用户也要能拿到（挂 control 会让非白名单 IP 撞上 basic-auth 弹窗） |
| `/album/ws`（WS） | auth | 连上即回一帧 `{type:"hello", token, ip, serverIp}` 然后等对端关闭。**给走本机反向代理的客户端用**：这类客户端 HTTP 走代理、WS 走直连，HTTP 请求的源地址被改写成服务器自己的地址，只有在 WS 握手时才看得到它的真实地址。页面把 `token` 记下来，之后所有相册请求带 `?ct=<token>`（连同 `<img src>`），服务端按令牌里记录的地址认定身份。令牌 2 小时过期，且**由服务端在握手时写入**、不接受客户端自报，所以伪造不了别人的地址。连不上就退回按源地址推导，页面照常可用。不走 `/message` 是避免在聊天里挂出一个假的在线人 |
| `/album/all?page=&size=&user=` | control | 全站已审相册（分页，`user` 按目录名过滤）＋ `users:[{user,count,pending}]` |
| `/album/review?page=&size=` | control | 全站待审队列 ＋ `owners:{name:[user]}`（谁提交的）与 `sources`（upload/save/sticker） |
| `/album/approve`（POST） | control | JSON `{"name"}` → 通过：复制进**每个提交者**的相册并从审核区删除 |
| `/album/reject`（POST） | control | JSON `{"name"}` → 驳回：删掉审核区那份 |
| `/album/ban`（POST） | control | JSON `{"name"}` → 拉黑：进举报黑名单 + 删掉相册/审核区/表情包里的全部副本（之后谁都不能再存/发） |
| `/album/save`（POST） | control | JSON `{"name","user"}` → 把别人的（或待审的）图复制进自己的相册 |
| `/album/adminDelete`（POST） | control | JSON `{"name","user"}` → 删指定用户相册里的那一份 |
| `/migrateAlbum` | control | 一次性迁移：`cache/picture/<用户名>/*` 全部搬进 `cache/album/<用户名>/`（幂等，返回 `{scanned,moved,deduped,failed}`） |

### 相册与表情包的分工

- `cache/album/<用户名>/` = **已审核**的相册；`cache/album/review/` = 所有人共用的**待审区**，
  `review/index.json` 记着每张图是谁提交的。图片文件名一律是内容哈希，同一张图只存一份磁盘副本。
- `cache/picture/<用户名>/` = **聊天表情包**（聊天页 🖼️ 面板里能选、能发、能设头像）。
- 上传、以及全屏查看器的 💾、裁剪并保存，**都先进 review**；control 在相册页「审核」标签里
  通过 / 驳回 / 拉黑 / 保存到自己的相册。普通用户只能看到并操作自己的那一份。
- 两处可互相搬运，都是**复制**、都不删源：相册 →「移到表情包」进 `cache/picture`；
  表情包 →「从表情包收录」再走一遍审核。想彻底把表情包并进相册，跑一次 `/migrateAlbum`。
- 改名（`/resetName`）会连带迁移相册目录与审核区归属表。

### 禁言

control 用户可以临时禁言某人（`/control` 面板的「禁言」卡片，或 `GET /control/mute`）。被禁的人
**仍然能看历史、能收新消息**，只是发不出新的 —— 文字与图片一起拦（两者都走 `send` 帧同一个入口）。

- 时长：缺省 10 分钟，上限 1440 分钟（一天）。`minutes` 传 0 或负数一律 400，不会被解释成"永久"。
- **改时长就是覆盖**：对同一个人再禁一次，`until` 被整个替换成新的解禁时刻，不会累加。
- 解除用 `action=unmute`；`unban` 那个名字留给图片封禁，两者不要混。
- 到点自动失效：`active()` 读的时候就把过期条目滤掉，**不依赖任何清理动作**。写盘时会顺手丢掉过期条目，
  否则这份文件只增不减。
- 立刻生效：改完状态会向这个人的全部在线连接推 `{"type":"muted","muted":…}`，聊天页据此置灰/恢复输入区。
  没在线就什么都不推，他下次打开页面走 `/mute` 拿状态。
- 只在服务端生效：页面置灰只是提示，真正的拦截在 `handleSend()` —— 手搓 WS 帧一样发不出去。
- 撤回（`del`）不受禁言影响：自己发错了仍然可以收回。
- **改名会失效**：禁言记录按用户名存，`/resetName` 之后旧名字的记录就再也匹配不上了。
- 落盘 `cache/mute/mutes.json`，跨重启保留（只放内存的话，被禁的人等一次重启就解除了）。

### 图片举报

聊天页鼠标悬停在**别人的图片**消息上会浮出「举报」按钮（自己的图不显示 —— 自己撤回即可）。上报的是
「发送者 + 时间」，**不含图片文件名**：文件名由服务端回存档里查，客户端能指定文件名的话，报一个别人的
名字就能删掉他的图。

- 计数：**6 个不同用户**，或 **1 个 control 用户**（`Control.allowed()` 的 IP 前缀白名单，与 `/canControl`、
  视频限速豁免同一份）。同一人重复举报只算一票。未达标时只回举报者本人 `{"type":"reported"}`（不广播，
  谁举报了谁是隐私）。
- 达标后：删掉**所有位置**的副本（`cache/picture/`、`cache/album/<用户名>/`、`cache/album/review/`、
  旧 `cache/` 根 —— 同一张图可能被多人各存一份、也可能已经被搬进相册）→
  把引用它的消息从**全部**存档里抹掉（同一张图在不同会话里发过几次就撤几条）→ 向相关会话广播 `del`
  → 把 `<sha256>.<ext>` 记进 `cache/report/votes.json` 的 `banned` 名单。
- 封禁后：`/img/<name>` 与 `/album/img/*` 一律 404；`/savePicture`、`/album/upload`、`/album/fromSticker`
  都 403；`/pictures`、`/album/list`、`/album/review` 不列出；聊天里再发这张图（`ImageB64:`
  重传或 `ImageRef:` 引用）都被拒。**名单跨重启保留**，否则票数每天归零、被撤的图第二天就回来了。
- 已知限制：`/img` 响应带一年 `immutable`，举报前已经看过的客户端仍会从自己的 HTTP 缓存里画出这张图，
  服务端收不回。真正让它消失的是被撤回的那条消息（页面不再有节点去请求它）；前端在收到图片的 `del`
  帧时会顺手清掉本机 IndexedDB 里的副本。
- 误封有出口：`/control` 面板的「图片举报」卡片列出累计中的举报（谁报的、差几票）与已封禁的图，
  可逐个撤销封禁（`/control/unban`）。撤销只放行这张图以后能再发，**封禁时删掉的图片与消息不会回来**。

## Control（控制）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/canControl` | — | 当前 IP 是否在 control 白名单，返回 `true`/`false`（前端据此隐藏控制端按钮） |
| `/control` | control | 跳转 `control.html`：control 快捷操作面板（开关服务器/开关视频/用户改名移除/禁言/撤销图片封禁/日志） |
| `/control/status` | control | 面板状态汇总 `{serverIp, state, video:{open,manual,available}, timetable:{inClass,period,week}, online, users, mutes, banned, pending}`（`no-store`） |
| `/control/mute?action=&name=&minutes=&reason=` | control | 禁言某人 / 改时长 / 解除（见下方「禁言」）；`action` 缺省 `mute`，`minutes` 缺省 10、上限 1440 |
| `/control/unban?name=` | control | 撤销对某张图片的封禁（`name` 为 `<sha256>.<ext>`）；只从黑名单移除，**已删的图片与消息不会恢复** |
| `/log` | — | 最近日志文本 |
| `/userList` | — | 用户列表 JSON |
| `/start`、`/exit` | control | 切换 `Control.state`（只影响 auth 放行逻辑，不停服）；`/exit` 后普通用户的页面每 20 秒轮询 `/serverStatus`，看到关服就自动跳到 `/block`，control 用户不受影响 |
| `/completelyExit` | — | **真的停服**：关掉 80 与 HTTPS 端口的监听（`Control.state` 只拦普通用户，这个连 control 一起停），客户端拿到 `ERR_CONNECTION_REFUSED`。**免鉴权**：跳转页上的「完全停止」按钮对所有用户开放，挂 control 的话普通用户点一下只会撞上登录框。复活入口只剩旁路端口 `http://<本机IP>:11451/revive` |
| `/revive` | 地址/口令 | 在**旁路端口 11451** 上（不在 80/1145），把完全停掉的主服务重新拉起。只认 control 白名单 IP 或 `?p=114514`；主服务在跑时回"本来就在运行" |
| `/status` | — | 旁路端口上的电源状态：`running` / `stopping` / `down`（`/revive` 的同门诊断口） |
| `/serverStatus` | — | 服务器开关状态 `{"up":true\|false}`（`no-store`，永远可达）。全站页面靠它感知 `/exit`，control 用户恒回 `true`（否则会被自己踢出控制面板）。**注意它探不到 `/completelyExit`** —— 那时整个端口都没了，只能用旁路端口的 `/status` |
| `/block` | — | 关服后普通用户被跳转到的提示页 |
| `/openVideo`、`/closeVideo` | control | 手动打开 / 手动关闭视频模块（**手动状态优先于课表**，非正课也能关；只到下次上下课切换为止） |
| `/autoVideo` | control | 清掉手动覆盖，回到跟随课表判定 |
| `/addUser?ip=&username=` | control | 添加白名单用户（用户名不能含 `-` 与控制字符） |
| `/removeUser?ip=` | control | 移除白名单用户 |
| `/resetName?ip=&username=` | control | 改名，并连带迁移旧名下的聊天记录、图片、AI 会话与页面配置（回 `{users, migrated}`）；用户名不能含 `-` 与控制字符，也不能改成别人正在用的名字 |
| `/vnc` | control | 重定向到 `http://<serverIp>:5901` |
| `/defaultFileDir` | control | 运行中 jar/classes 目录绝对路径 |
| `/help` | control | 本页 |

## Music（网易云）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/music` | auth | 跳转 `music.html` |
| `/searchMusic?keyword=&offset=&limit=` | — | 搜索歌曲（默认 limit=10） |
| `/getLyrics?id=` | — | 歌词（lrc/tlyric/romalrc/逐字 yrc） |
| `/getMusicUrl?id=&level=` | — | 播放/下载地址（level 如 lossless） |

## Video（B 站）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/video` | auth | 跳转推荐流页 `video/index.html` |
| `/recommend?fresh=&pageSize=` | — | 推荐流，`fresh` 递增翻页；风控时降级热门榜 |
| `/searchByType?keyword=&type=video\|user&page=` | — | 搜索（`/searchUser` 等价专用入口） |
| `/videoInfo?bvid=或aid=` | — | 视频详情（分P、UP主、统计） |
| `/videoStreamInfo?bvid=&cid=&qn=&tryLook=` | — | DASH 取流信息；`tryLook=1` 免登录 1080P |
| `/videoStream?bvid=&cid=&qn=&codecid=&kind=&format=` | — | 视频流代理（透传 Range）。语义参数由服务端换成真实签名地址，同一路流 URL 恒定、可长缓存；`kind` = `v` 视频 / `a` 音频 / `m` MP4 单流，`format` = `dash`/`mp4` |
| `/videoStream?url=` | — | 旧式直传上游地址（保留兼容，每次地址都不同、缓存复用不了）。两种入参都只放行 B 站 CDN 域名；非 control 客户端限速 300 KB/s |
| `/biliImg?url=` | — | 图片代理（任意 http(s) 图片地址）；落盘 `cache/bilibili/`，同一 URL 只回源一次，目录每次启动清空 |
| `/videoComments?aid=&page=&sort=` | — | 评论（3 热度/2 时间/1 混合，游标翻页） |
| `/userInfo?mid=` | — | UP 主资料（App 优先，Web 降级） |
| `/userSpace?mid=&cursor=&order=&pageSize=` | — | 空间投稿（App 游标翻页优先） |
| `/userDynamic?mid=&cursor=` | — | 空间动态（软限流自动重试） |
| `/videoStatus` | — | 视频模块是否开放，返回 `{"open":true\|false}`（`no-store`）。正课时段关闭娱乐模块，前端每 20 秒轮询它，见下方课表段 |

## Ai（AI 对话）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/ai` | auth | 跳转 `ai.html` |
| `/ai/chat` | — | SSE 流式对话（OpenAI 兼容上游转发）。`?images=<目录>/<文件名>` 可重复，最多 4 张，随消息一起发给模型（`/album/img` 的引用；服务端按请求者身份校验，看不到的图等于没发） |
| `/ai/history` | — | 按 IP 的会话历史 |
| `/ai/clear`（POST） | — | 清空当前会话 |

## File（文件浏览，均 control）
| 端点 | 用法 |
|---|---|
| `/file` | 跳转 `file.html` |
| `/listFile?path=` | 目录条目（缺省列本地磁盘） |
| `/fileContent?path=` | 附件方式流式下载文件 |

## Terminal
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/terminal` | control | 跳转 `terminal.html`；WS 帧 `{"cmd":"..."}` → `{"out":"...===EXIT <code>"}` |

## Play（小游戏，谁是卧底 / 狼人杀 / UNO）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/play` | auth | 跳转 `play/index.html`：游戏选择 + 房间列表 |
| `/play/undercover` | auth | 跳转 `play/undercover.html`：「谁是卧底」房间 |
| `/play/werewolf` | auth | 跳转 `play/werewolf.html`：「狼人杀」房间 |
| `/play/uno` | auth | 跳转 `play/uno.html`：「UNO」房间 |
| `/play/doudizhu` | auth | 跳转 `play/doudizhu.html`：「斗地主」房间 |
| `/play/ws` | auth | 实时游戏的唯一 WebSocket；单行 JSON 一帧，房间列表也走这里（`{"type":"lobby"}`） |
| `/playStatus` | — | 小游戏是否开放，返回 `{"open":true\|false}`（`no-store`）。与 `/videoStatus` 同源同判据（共用 `VideoGate`），前端每 20 秒轮询，见下方课表段 |

房间状态**全在内存里**，进程重启即全部消失 —— 一局游戏本来就只有几十分钟，没有值得落盘的东西。

**正课期间小游戏与视频一起关闭**：Play 不另立开关，直接用 `VideoGate` 那份状态（课表判定、
`/openVideo`/`/closeVideo` 手动覆盖、control 豁免三者完全一致）。关闭时 `/play*` 入口与
`/play/ws` 回 403 JSON，`/resources/play/` 下的页面 302 回课表；已经在房间里的人由
`play/play.js` 轮询 `/playStatus` 发现被关后整页跳走（对局随之中止 —— 状态在服务端内存里，
下次进来是新局）。

客户端 → 服务端：`{"type":"create","game":"undercover"\|"werewolf"\|"uno","name"?}`、`{"type":"join","room":"ABCD"}`、
`{"type":"resume","room","seat"}`（断线重连）、`{"type":"lobby","game"?}`、`{"type":"action","action","data":{}}`、
`{"type":"chat","text","scope":"public"\|"wolves"}`、`{"type":"disband"}`（房主解散房间）。

服务端 → 客户端：`{"type":"joined",...}`（带 `name`＝座位名、`title`＝房间别名）、`{"type":"state","room","game","seat","state":{}}`、
`{"type":"roomList","rooms":[...]}`、`{"type":"closed","room","text"}`（房间被解散，页面回大厅）、`{"type":"err","text"}`。

要点：

- **房号 4 位**，字母表去掉 `0/O/1/I`（念出来不会混）；**座位号 8 位**，一个座位同时只有一条连接，新连接顶掉旧的，所以换设备/换标签页请用 `resume`。
- **玩家名取自服务器用户列表**：座位名就是 `userList.json` 里登记的账号名（与 `/whoami`、聊天页显示的是同一个），**不能在房间内自己起名** —— 名字归账号所有，换台设备进来还是同一个名字，也没人能冒充别人。未登记的 IP 才退化成按座位顺序的「玩家N」；同一个账号开多个座位时第二个起叫「<名字>2」。账号改名后重新加入/接管座位时显示名会跟着更新（`Room.syncSeatName()`）。
- **建房时填的那一栏是房间别名**（`room.title`，可留空），只用于大厅列表与顶栏辨识房间，不是任何人的名字。
- **房主可以解散房间**（`{"type":"disband"}`，仅房主）：房间里每条连接都收到一条 `closed` 帧然后被断开，房间立刻从内存与大厅列表里消失，所有人回大厅。解散不保留任何东西 —— 房间本来就是内存里的临时物。其余场景（房主掉线、房间空置）走的是 10 分钟空闲回收，房间不会因为有房间别名就一直挂着。
- **房主 = 首个入座者**，房主只剩 `start`／`config`／`endGame` 三件事 —— 开始投票、结束投票、平票裁决、强制结算夜晚**都不再由房主管理**，全部自动推进。房主出局后**自动转移**给下一个存活玩家（`GameEngine.ensureHost`），否则最容易被针对的位置一出局整局就卡死。
- **同一个账号在一个房间里只有一个座位**（多标签页支持**默认关闭**）：设置页「小游戏 → 多标签页支持」开关存在 path=/ 的 Cookie `ls_play` 里（`lib/play-prefs.js`），游戏页发 `join`／`resume` 时把它一并发过去（`multiTab` 字段）。关着时同一个账号再进一次房间，**后进的那一页接管原来的座位**，被接管的一页收到一条带 `fatal: true` 的 `err` 帧（「该座位已在别的页面登录」）后断开且**不再重连** —— 不接管的话一个人开两个标签页就等于在投票里投两票，而没有 `fatal` 标记的话两页会互相顶号、永远在抢同一个座位。开着时不接管，一个标签页一个座位（单人测狼人杀全靠它）。刷新页面走的是 `resume`（带 sessionStorage 里的 `seat`），不受这个开关影响，永远是回到自己原来那个座位。
- **开局前房主可以移出已离线的玩家**（`action:"kick"`，`data:{seat}`，仅房主、仅 `waiting` 期）：一直挂着的掉线座位会让「全员在线」这条校验永远过不去，等一个不会回来的人没有意义。只允许移出 `online == false` 的座位（在线的让人家自己走，房主随手一点就把活人赶出去太危险），也不能踢自己。
- **开始游戏时全员必须在线**：房主点开始时只要还有一个座位离线就直接拒绝，并列出在等谁（`state.canStart` 也会因此为 `false`，面板上显示「等待上线：…」）。理由是一开局就有人不在，夜里那一步只能由服务端代打，等于凭空替他对局。
- **重开一局身份一定重洗**：`start` 每次都重新分配（卧底座位、狼人/神职/平民），并且**主动避开上一局的分配** —— 5 人局只有 5 种分法，纯随机时连撞两局有 20%，撞上一次就会有人以为身份是固定发的。重试有上限，凑不出新分配就接受结果，不会因为撞车开不了局。
- **发言 → 投票全自动**：讨论阶段每人发一条公共频道聊天即算发言（`noteSpoken`），全员发完自动进投票；投票阶段全员表态（投票**或弃票**都算表态）后**再等 5 秒**结算，给人反悔/看票型的余地。没人表态就等超时：讨论 180 秒、投票 90 秒，到点按已投的票结算，没表态的算弃票。平票或全员弃票都判「本轮无人出局」，不再让房主裁决 —— 谁当房主直接决定谁死是不合理的。
- **`state` 按座位裁剪后再发**：`broadcast` 对每个座位单独调 `engine.view(room, seat)`，不走「生成一份广播给所有人」—— 这是唯一防泄漏的出口。
- 「谁是卧底」：**所有平民共用一个词、所有卧底共用一个词**（每人发不同的词会让「猜谁和大家不一样」失去判据）。**`myRole` 在进行中恒为 `null`**，只有自己出局或 `finished` 才给 —— 一开局就知道自己是卧底的话这游戏没得玩。`players[]` 里**永远没有 `word` 字段**，谁都看不到别人的词，出局的也一样。
- 「谁是卧底」出局日志形如「小明 被放逐，身份：卧底」—— **只公布身份，不公布词**（三种身份「卧底/空白/平民」都必须公开，否则「谁是卧底」根本没法往下推）。狼人杀反过来：**身份一律不公开**。
- 房主可在 `waiting` 期自定义词组（`config{group}`）：**必须恰好两个词，第一个是平民词、第二个是卧底词**（`苹果,梨`），按 `[,，、\s]+` 切分、去重，每词不超过 16 字符；`group:""` 恢复内置随机词组。词组与卧底人数、空白人数**跨局保留**在房间上。
- **自定义词组局中不公布、结束时公布**：`state.customGroup` 只回给房主（其他人拿到 `null`），房间日志只写「房主设置了自定义词组」而不写具体是哪两个词 —— 局中摊牌等于把「谁描述的和你不一样」这个唯一判据送出去。**对局结束后照常公布**（`本局平民词：… 卧底词：…`），跟内置词库一样：不公布的话玩家连复盘时谁描述得像卧底词都无从谈起。
- **用自定义词组时房主下场观战**：词组是房主自己定的，他握着答案，参与就等于作弊。`start` 时把房主加进 `room.spectators`，他不进存活名单、不发言、不投票（动手会报「你在观战，不参与这一局」），但**依旧是房主** —— 还能改词组、解散房间、开下一局。改回内置随机词组后房主自动回到游戏。
- **空白玩家**：房主可设 `config{blank}`（0..4，默认 0），抽中的座位拿不到任何词（`myWord` 为 `null`、`myBlank` 为 `true`），不知道自己「该说什么」正是这个玩法 —— 别人说不清自己是词里哪一个，他也说不清。空白从**非卧底座位**里抽，且至少留 1 个真平民（人多时房主设多了会被夹到合法值）。
- **空白玩家可以猜平民词**：`action:"guess"`、`data:{word}`，`state.canGuess` 为 true 时前端会给出输入框，`state.guessLeft` 是剩余次数。**猜中直接判空白胜利、本局结束**（`result = "blank"`）；猜错只扣一次机会，不结束本局。**整局三次机会**（`GUESS_TRIES = 3`）—— 不设上限的话空白把内置词库挨个试一遍必中，这个身份会从「赌一把」变成「稳赢」；三次刚好留出「从描述里听出个大概」的余地。
- 内置词库**只在服务端**（`PlayUndercover.BUILTIN_GROUPS`）—— 放进 `resources/` 就等于把答案挂到 `/resources` 上。
- 「狼人杀」5 种角色（狼人/预言家/女巫/守卫/平民），**4 ≤ 人数 ≤ 12**：4 人=狼1预1女1民1（无守卫）；5 人各 1；6-8 人=狼2预1女1守1+民（n-5）；9-11 人=狼3；12 人=狼4+民5。
- 夜间**按顺序轮流行动**：守卫 → 狼人 → 女巫 → 预言家，每一步收齐才轮到下一个，最后一步交完**自动结算**。顺序不能乱：女巫必须排在狼人之后，她才知道今晚刀口是谁（`state.wolfVictim` 只对女巫、只在夜里下发）；守卫排最前，守护才先于狼刀生效。轮到谁由 `state.nightStep` 给出，没轮到自己时面板会显示「现在轮到 X 行动」。**每一步限时 60 秒**，无操作就替他自动完成并跳过（守卫随机守一个合法目标、狼人全体统一刀一个随机好人、女巫**默认不用药**、预言家随机查一人）—— 女巫的默认值刻意是「不用药」：药只有一瓶，自动替人挥霍比这夜空过更糟。
- **多个狼人必须同时指向同一个人**才能进入下一步：各自投完但意见不一致时，夜晚会**停在这一步**等他们商量（每个人都能从 `state.wolfVotes` 看到队友当前投了谁，改票会重新计时 60 秒），不是「按票数决胜」也不是直接空刀。60 秒内还没统一，系统替全体狼人统一刀一个随机好人。
- **行动者离线时由服务端代打**：当前步骤的行动者全部不在线（`state.nightStepOffline` 为 true）时，服务端不再等满 60 秒，**缓冲 5 秒**后就替他做决定并跳到下一步 —— 5 秒是留给「刷新页面」的，否则按一次 F5 就等于放弃本次行动。代打的默认值同超时：守卫随机守一个合法目标、狼人全体统一刀一个随机好人、女巫**不用药**、预言家随机查一人。日志会写明是「离线」还是「超时未行动」，不会让人以为是自己点错了。
- **离线狼人不参与这一刀**：狼人这一步只等**在线**的狼人达成一致（`state.wolfVotes` 里也只会有他们），一只狼关了页面不会让剩下的狼永远凑不出一致、把整夜卡死。只有在**所有狼人都离线**时才退化成由服务端替全体狼人统一决定，此时前端会在刀口摘要前写明「离线的狼人不参与这一刀：…」，免得在场的人以为还差他一票。
- 女巫**解药与毒药各只有一瓶**，整局不恢复，也可以都不用。用药时才扣，`state.antidoteLeft` / `poisonLeft` 只对女巫下发。
- **预言家只查得出「好人 / 坏人」**（`seerChecks` 的值是 `good`/`bad`），不告诉具体角色 —— 一次查验就报出「女巫」等于把整局拆了。
- **出局不向活人公布身份**：放逐与夜死都只公告名字，**还活着的人**看 `players[].role` 一律是 `null`（`finished` 后才全部公开便于复盘）。
- **出局者看得到全场身份，但不能再发言**：`players[].role` 对**已经出局的人**全程下发 —— 他已经说不了话、投不了票，继续瞒着只是让人干看着屏幕等下一局。发言入口由服务端 `GameEngine.canChat()` 把门：局中出局者发 `chat` 会拿到 `err`「你已出局，不能发言」，前端也把输入框置灰（`play.js` 的 `canChat`/`syncChatBar`）；等待期与结束后不限，**观战者不受限**。这条对两个游戏一致。
- **观战者（自设词组的房主）看不到身份**：`room.spectators` 里的人既不在存活名单也没出局，给他全场身份等于场边多了个裁判，随时能报给还活着的人。
- 夜间结算顺序：守卫守护 → 狼人袭击（被守护则免刀）→ 女巫解药（未被守护、女巫存活、有解药、目标不是女巫自己）→ 女巫毒药（**无视守护**）→ 天亮**只公布死亡名单、不公布身份** → 清空上一夜守卫目标 → 判胜负。
- **同守同救 = 奶死**：守卫守的人和女巫救的人是同一个时，两个保护叠在一起反而把人送走（这一刀本来已被守卫挡掉）。解药照扣 —— 女巫事先无从知道守卫守了谁，这也正是它的博弈点。
- 女巫不能自救、同夜不能既救又毒同一人；守卫不能守自己、不能连续两晚守同一个人。
- **死掉的神职由服务端照常「代报」行动**：某张牌本局发过、但持有者已经全死时，那一步**不会从夜里消失**，而是停 `DEAD_STEP_MS = 2` 秒后报出与活人**完全相同**的一句话（「守卫完成了守护」「女巫完成了行动」「预言家完成查验」）。步骤一消失、或者措辞与活人不一样，日志本身就是身份播报器 —— 少一行就知道那个神职已经出局了。
- **夜间行动日志不写玩家名，也不写用了什么药**：只报「守卫完成了守护」「狼人完成了狩猎」「女巫完成了行动」「预言家完成查验」这类抽象文案。写「守卫守护了小明」「小明 选择了袭击目标」等于给全场直播谁是什么身份、刀口指向谁；写「女巫使用了解药」更是直接告诉狼人「这一刀被救了，下次换个目标」，写「女巫使用了毒药」等于凭一句话坐实一个死人是谁杀的。**守卫挡刀、解药救人也一律不写** —— 夜里谁动了手只能靠白天盘。天亮只公告「昨晚出局：某某」或「昨晚是平安夜」，不写死因、不写身份；女巫自己的刀口仍只在 `state.wolfVictim` 里单独下发。
- 胜负：卧底局三阵营 ——「卧底与空白都出局 = 平民胜」「卧底出局但还有空白 = **本局继续**」「空白人数追平平民数 = 空白胜」「存活卧底 ≥ 存活平民 = 卧底胜」；狼人杀「狼人全灭 = 好人胜」「存活狼 ≥ 存活好人 = 狼人胜」。

### UNO（`game/PlayUno.kt`）

规则出处是仓库里的 `docs/uno-rules-checklist.md`（逐条带 Mattel 官方说明书出处的规则清单）与 `docs/uno-support-scope.md`（支持范围与验收标准），代码里只写「机器怎么裁决」。

- **人数 2~10，每人 7 张**，经典牌堆 **108 张**：四色各 19 张数字牌（`0` 一张、`1~9` 各两张）、四色各 2 张「跳过 / 反转 / +2」（共 24），外加 4 张万能、4 张万能 +4。开局翻一张作顶牌，首发者是**房主的下家**。
- **出牌匹配**：同色、同数字、同符号三者满足其一即可；万能牌任何时候都能出（即使手上有别的能出的牌）。
- **`state.playable` 是唯一的可出牌判据**：服务端算好合法牌 id 列表下发，前端只按它亮按钮，**不自己比颜色数字** —— 两边各算一套，迟早会不一致。
- **跳过**下家失去回合；**反转**改方向，**两人局反转等同跳过**（出牌者再来一回合，这是官方口径不是简化）；**+2** 下家摸 2 并失去回合。
- **万能 +4**：只在该玩家**手上没有当前颜色的牌**时才合规（有相同数字或符号不算违例）。下家可以选择「接受摸 4 并失去回合」或「质疑」：质疑成立则出牌者改为自己摸 4、质疑者不摸并继续出牌；质疑失败则质疑者摸 **6** 张并失去回合。无论结果如何，出牌者指定的颜色都照常生效。
  - **+4 不在出牌阶段拦截，而是在质疑阶段裁决**。出牌那一刻服务端快照「他手上是否还有当前颜色的牌」，等被罚的人表态再按快照判。若出牌时就硬拒，违例根本不可能出现，质疑机制等于白写。本人 `state.wild4Risky` 会在有同色牌时给出提示，但不禁止出牌。
- **`stacking` 叠加开关（房主可切换，默认关）**：关 = 官方口径，`+2` 与 `+4` **都不可叠加**，罚牌当场结清。开 = 房规，**只允许同类累加**（`+2` 接 `+2`、`+4` 接 `+4`），**跨类型一律拒绝**（`+2` 接在 `+4` 上、`+4` 接在 `+2` 上都不行）；接不住的人一次摸完累计值并失去回合。**叠加模式下不提供质疑** —— 那时 `+4` 没有颜色限制，违例无从判定，两个机制是互斥的。
- **摸牌分两种来由，不能合并**：没牌可出而摸 → 摸 1 张，能出就出、不能出则回合结束；**手上有牌却主动摸** → 摸 1 张后本回合**只能出刚摸到的那一张**，手上原有的牌不能再出（否则主动摸牌就等于白送一次换牌）。
- **抽牌堆用尽时保留弃牌堆顶牌、其余重洗回抽牌堆**继续 —— 顶牌不能洗进去，否则玩家不知道当前该匹配什么颜色。
- **单局定胜负**：谁先出完谁赢（`result="win"` + `state.winnerSeat`），**不做 500 分累计**。结束时按官方分值给出各家剩余手牌分供复盘：数字 = 面值、跳过 / 反转 / +2 = 20、万能 / 万能 +4 = 50。**若最后一张是 +2 或 +4，先让下家摸牌再计分**（这些牌要计入被罚者的手牌分）。
- **防泄漏**：`state.hand` 只发自己的牌，别人只有 `handCounts` 里的张数；`players[]` 里没有任何牌面。
- **回合 90 秒、质疑 60 秒**，到点由服务端代打（摸 1 张并过牌 / 视为接受罚牌），日志区分「超时未行动」与「离线」；行动者全部离线时只等 5 秒缓冲（留给刷新页面）。没有这套兜底，一个人关掉页面整局就永久卡死。
- **UNO 是回合制卡牌游戏，不走「发言 → 投票」链路**：`GameEngine.usesDiscussFlow` 覆写成 `false`，否则玩家在牌桌上说两句话就会触发基类的「全员发言完毕 → 开始投票」，阶段当场错乱。回归见 `PlayEngineHookTest`。

#### 人机对战与多 AI

- **入口**：`waiting` 期房主点「🤖 添加 AI 对手」，发 WS 裸消息 `{"type":"addAI"}`（不是 action / config）。仅房主、仅 waiting 可用；显隐由服务端派生的 `state.canAddAI` 控制，前端不判身份、不推规则。
- **支持多 AI**：一间房最多 **9 个 AI**（房主 1 真人 + 9 AI = UNO 上限 10 人）。每加一个 AI，权威 `state.aiCount` 递增；`hasAI` 兼容旧前端仍表示"有没有 AI"。AI 座位名走 `Room.nextSeatName("AI")`，自动得到 AI / AI2 / AI3…，不与真人撞名。不提供移除 AI 入口（沿用解散重建）。
- **AI 不作弊**：每个 AI 座位有独立决策器（随机源按座位号派生、互不污染，同种子同座位可复现）；决策唯一输入是 `engine.view(room, aiSeat)` 裁剪后的 state（`state.playable` 等公开字段），**绝不读内部手牌/牌堆**；产出的动作经既有 `action` → `rejectPlay` 校验后提交，与真人走完全相同的路径。
- **多 AI 轮转**：`tickOwn` 按**当前权威回合座位**选决策器（不是取"第一个 AI"），轮到任一 AI 时立即行动，不等满 90 秒超时；被 +4 罚牌的 AI 也立即表态（默认接受）。AI 日志带 🤖 前缀，与「离线/超时未行动」代打文案区分。
- 范围与交互细节见 `docs/human-vs-ai-scope.md`、`docs/ai-entry-interaction-design.md`、`docs/single-ai-status-evidence-index.md`。


## Knowledge（知识网络）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/knowledge` | auth | 跳转 `knowledge.html`：一个页面，三个视图（网络图 / 列表搜索 / 回收站） |
| `/api/knowledge/whoami` | auth | 回 `{ok, me, control}`；页面启动的第一个请求，挂 auth 不挂 control |
| `/api/knowledge/capabilities` | auth | 回 `{ok, module, api, sw, endpoints, hints}`，`no-store`。`sw: true` 表示支持离线，`hints.scope`/`hints.script` 是注册参数 |
| `/api/knowledge/rev` | auth | 回 `{ok, rev}`，`no-store`；给轮询兜底用 |
| `/api/knowledge/graph?since=` | auth | 全量或增量快照 `{ok, rev, full, nodes, edges, removedNodes, removedEdges}`。`since=0`（或传未来值）回全量；节点在图里只带 `excerpt` + `bodyLength`，正文要单条取 |
| `/api/knowledge/node?id=` | auth | 单条详情 `{ok, node, edges}`，含完整 `body` 与它所有连线 |
| `/api/knowledge/search?q=&limit=` | auth | 搜索 `{ok, q, hits:[{node, match, score, tag}]}`。`match` 是 `tag` / `title` / `body` / `recent`，空 `q` 回最近变动 20 条 |
| `/api/knowledge/tags` | auth | 标签用量 `{ok, tags:[{name, count}]}`，按次数倒序 |
| `/api/knowledge/trash` | auth | 回收站 `{ok, items:[{node, deletedBy, deletedAt, restoreLeftMs}]}`；作者只看自己的，control 看全部 |
| `POST /api/knowledge/node` | auth | 新建 `{title, body, tags}`；带 `Idempotency-Key` 头可安全重试（10 分钟窗口，重发拿回同一条） |
| `POST /api/knowledge/node/update` | auth | 更新 `{id, version, title, body, tags}`。`version` 必须是读到的那个，否则 **409 并带回 `current`** |
| `POST /api/knowledge/node/delete` | auth | 软删 `{id, version}`，进回收站 |
| `POST /api/knowledge/node/restore` | auth | 恢复 `{id}`；作者 30 天内可恢复，control 不限 |
| `POST /api/knowledge/node/purge` | auth + control | 彻底删除 `{id}`，连带它的连线 |
| `POST /api/knowledge/edge` | auth | 连线 `{from, to, note?}`；**无向**，重复与自环都拒 |
| `POST /api/knowledge/edge/update` | auth | 改关系说明 `{id, note}` |
| `POST /api/knowledge/edge/delete` | auth | 断线 `{id}` |
| `POST /api/knowledge/tag/rename`、`/tag/remove` | auth + control | 改标签名（同名合并去重）/ 删标签（不动正文） |
| `/api/knowledge/export` | auth + control | 全量导出 `knowledge-graph.json`（含回收站内容） |
| `/api/knowledge/ws` | auth | WebSocket。连上先收 `{type:"hello", rev, me}`，之后每次改动收 `{type:"changed", kind, ids, by, rev, at}` —— **只推信号不推内容**，前端拿 `rev` 去拉增量 |

几个设计要点：

- **冲突而不是覆盖**：所有人共用一个知识库，编辑走乐观锁 —— 保存时带自己看到的 `version`，
  服务端比对，不一致就回 409 加对方现在的整条内容，页面弹「覆盖 / 另存为新条目 / 放弃」三选。
  最后写入者胜会静默吞掉别人刚写的东西，审核流又太重（用户明确否掉了这两个）。
- **软删 + 回收站**：删节点只打 `deleted` 时间戳，连线保留，恢复时整条回来；30 天后作者不能再自己恢复，
  control 可彻底删。彻底删才真删文件内容，这时才记进 `removedNodes`/`removedEdges` 让前端摘掉。
- **增量同步**：每次改动 `rev` 自增。`removedNodes`/`removedEdges` 只留最近 500 条，
  更早的被挤掉时把 `deltaFloor` 抬到被挤掉的最大 `rev`；`since < deltaFloor` 的请求直接回全量，
  免得前端以为"没收到删除就是还在"。
- **搜索按档排序而不是加权**：标签完全等于 1000、标签前缀 800、标签包含 600、标题 400、正文 200。
  加权求和时正文多写几遍关键词就能反超标签，「优先匹配标签」会形同虚设。
- **图库是本地文件**：`lib/cytoscape/cytoscape.min.js`（3.30.2，MIT，随包发布）。
  没有联网加载，局域网断开也能用。
- **布局坐标不上服务端**：节点的位置存在浏览器 IndexedDB（`knowledge_layout`），
  同一个人下次打开还是那个样子；别人看到的是他们自己的排布。增量合并时已有节点坐标一律不动，
  只有真正新增的节点才进布局计算 —— 否则每次有人改动所有人的图都会跳一下。
- **Service Worker（离线可读）**：`sw: true`，脚本是 `/resources/knowledge-sw.js`，
  作用域 `/resources/knowledge`（**必须显式传给 `register()`** —— 脚本在 `/resources/` 下，
  默认作用域是整个 `/resources/`，会把聊天/相册/视频页一起接管）。
  **只在安全上下文注册**：`https://<ip>:1145` 或 `localhost`；从 `http://192.168.x.x`
  进来时 `navigator.serviceWorker` 是 `undefined`，页面跳过注册、在线功能不受影响。
  策略：页面壳与静态资源 stale-while-revalidate（断网能开页），读接口网络优先、失败回退缓存，
  写操作**只排队新建**（`POST /api/knowledge/node`，靠 `Idempotency-Key` 幂等）；
  编辑/删除/连线/标签断网时直接失败 —— 它们带 `version` 乐观锁，重放一个基于旧版本的修改
  只会拿到 409，让用户以为存上了更糟。队列在 IndexedDB（库 `knowledge-sw`），
  联网后由 Background Sync 或页面的 `online` 事件重放，顶栏下面有提示条显示待同步条数。
- **离线时能看正文**：点开过才进 SW 缓存不够 —— SW 缓存的是 URL，`node?id=xxx`
  每条独立，离线点没打开过的条目只剩"加载失败"。所以正文另存一份到本机 IndexedDB
  （`bodyKey(id)`，30 天，超 20000 字不落盘），联网时按「最近改过」倒序预取前 120 条，
  每条间隔 120ms。版本比对用 `v.version !== n.version`，不匹配就如实说「还没存到本机」，
  不拿旧内容充数。列表、图谱、本地搜索在离线时都退化为查本机副本。
- **没有 Service Worker 时也能离线看**：从 `http://192.168.x.x` 进来时
  `navigator.serviceWorker` 是 `undefined`，SW 帮不上任何忙。这种情况靠本机 IndexedDB：
  图谱快照（`knowledge_graph_snapshot`，合并后的整表 + 90 天）与正文都存在本机，
  服务器断掉后**当前已打开的标签页**照样能看图谱、翻正文、本地搜索。
  代价是刷新或新开标签页就打不开了（页面壳没地方缓存）—— 提示条会把这句话写清楚，
  不承诺做不到的事。**页面每 20 秒探一次 `/serverStatus`**：光靠请求失败发现不了
  "用户开着页面不动、服务器在背后关了"，那种情况下数据还在内存里，看着一切正常。
- **TikZ 图离线也能画**：`tikzjax/` 共 6.2MB 全部**预装**（不是"用到再缓存"，
  那只有联网时成立）。三组资源各管一件事，缺哪组坏哪样：
  `run-tex.js` + `tex.wasm.dat` + `core.dump.dat` + `tex_files/*.dat`（249 个）决定
  **能不能编译**；`fonts.css` + `fonts/*.woff2`（152 个）决定**图里的字能不能显示**。
  `run-tex.js` 尤其容易漏 —— TikZJax 把它 fetch 成文本再 `URL.createObjectURL`
  变成 worker，SW 不接管这个请求离线时 worker 都起不来。
  字体清单从 `fonts.css` 里解析（不写死文件名），宏包清单是构建期生成的
  `tex_files/index.json`（资源都打进 jar，运行时枚举不了目录）。
  408 个文件一次性预装会把连接数打满，所以限并发分批装，单个失败不中断安装。
- **没有 SW 时的 TikZ**：SW 装不上（`http://192.168.x.x`）时，页面自己在
  `prefetchTikzRuntime()` 里把同一批资源拉一遍，只为让它们进 HTTP 缓存
  （`Server.kt` 给 `.dat`/`.woff2` 设了 7 天 `max-age`）。用 IndexedDB 的
  `knowledge_tikz_cached` 记标记，拉过一次就不再拉；有 SW 时直接跳过——
  那边 install 已经全装了，再拉等于下载两遍。**为什么要这一步**：TikZ 不是
  "把文本画成图"，是在浏览器里跑整个 TeX 引擎（wasm 118KB + core.dump 2.6MB
  + macro 包 249 个 1.4MB + 字形 152 个 1.5MB，合计 6.2MB），正文里那几行
  `\draw` 只是给编译器的输入。不预拉的话，用户只在线编译过 A 图，离线想编译
  一张用 `circuitikz` 的 B 图就会因为缺宏包而失败 —— 也就是"部分图片编译失败"。
- **跳转页（`browser.html`）也有离线支持**，用独立的 `browser-sw.js`（作用域 `/resources/browser`，
  与知识页那个互不覆盖）：它只做页面壳预缓存 + `/canControl` 网络优先，**没有**离线队列
  （那一页没有任何写操作）。`/serverStatus` 刻意不缓存 —— 它是"服务器还活着吗"的探针。
  判断"现在能不能用"时**不能只看 `navigator.onLine`**：局域网里最常见的是服务器关了/换了 IP，
  此时网卡正常、`onLine` 仍是 `true`，而这一页又能从缓存打开，看着一切正常却点哪都报错。
  所以额外探一次 `/serverStatus`（2.5 秒超时 + 手动「重试」）。连不上时没有缓存的按钮置灰，
  知识页按钮改指 `/resources/knowledge.html`（`/knowledge` 是服务端重定向路由，离线到不了），
  并且只有在 knowledge-sw 确实装过之后才允许点（用 `getRegistrations()` 逐个比作用域）。
- **跳转页最后一排有「完全停止」按钮**（ap 那一行的下一行，独占一行，**所有用户**可见）：
  点了**直接停服，不弹二次确认**。停的是主引擎，80/1145 会真的不再监听，刷新本页就是
  `ERR_CONNECTION_REFUSED` —— 这一页自己也跟着打不开，所以停完**不往页面上挂复活链接**，
  只把按钮改成「已停止」。复活入口只有旁路端口那一个：`http://<IP>:11451/revive?p=114514`
  （固定地址，记不住就存到手机里）。服务器若因旁路端口没起来而**拒绝**停服（HTTP 503），
  那段原因会原样显示在页面顶部，按钮恢复成可点 —— 不要自己另编文案。

## Network（网络代理）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/`、`/client-lzysso/h5-sso` | auth | 跳转 `browser.html`（SSO 落点） |
| `/download?url=&inline=` | — | 下载代理；`inline=1` 时将 CSS/HTML 相对 URL 改写为绝对 URL |
| `/resources/...` | — | 静态资源（各页面 HTML/CSS/JS） |
| `/environment` | auth | 跳转 `environment.html`：浏览器能力检测页 |
| `/api/assets` | — | 列出 `/resources` 下全部 `.js`/`.css`（`{assets:["lib/theme.js",…]}`），供设置页「强制刷新」逐个回源；`no-store` |

## Timetable（课表）
| 端点 | 鉴权 | 用法 |
|---|---|---|
| `/timetable` | auth | 跳转 `timetable.html`：只读课表，内容全部来自 `timetable.json` |
| `/timetable/now` | auth | 返回服务端"现在"：`{day, dayName, hour, minute, minutes, date, time, epochMs, week, satTrack}`，`day` 周序周一=0，`week` 教学周次，`satTrack` 周六该用 `A` 还是 `B`。页面据此高亮今天那列与当前那节，不依赖客户端时钟 |

页面**不保存个人课表**（不写 Cookie、不推 `/api/prefs`），改 `src/main/resources/timetable.json` 即更新所有人看到的内容。

两张表：
- 主表 = 周一~周五 + 周日。作息 `WEEK_BELL`：早自习 07:30-08:00；上午 5 节 08:00 起、每节 40 分钟课间 10 分钟，
  第二节后 09:30-09:50 大课间（后面再补 10 分钟课间，第三节正好 10:00），第五节 50 分钟到 12:30；
  午休 12:30-14:30；下午 4 节 14:30 起；17:40 放学后晚饭 17:40-18:30；
  晚自习 18:30-20:00 / 20:10-21:30 / 21:40-22:30。周日白天不上课、也没有第三节晚自习（格子标 `na` 灰底）。
- 周六单独一张表。作息 `SAT_BELL`：**没有大课间**，上午 5 节都是 40 分钟 + 10 分钟课间，08:00 开始 → 12:00 放学，
  午休 12:00-14:30，下午与平时相同，**没有晚自习**。周六上午有 A/B 两套课表，页内按钮切换：
  A 用 `cells` 的 `5-1`..`5-5`（数学 数学 物理 英语 英语），B 用 `satB` 的 `5-1`..`5-5`（语文 语文 自习 化学 生物）。
  **默认按教学周自动选**：第 1 周从 2026-08-31（周一）起算，单周 A、双周 B；
  周六表标题旁显示"第 N 周 · 单/双周"。手动点按钮后本次会话内以手动为准。

左侧竖列按时段纵向合并（`上午`/`下午`/`晚自习`），由 `segsOf()` 按 `part` 连续段算 `rowspan`。
格子键统一为 `"<周序>-<节次>"`（周序 0=周一 … 5=周六，节次 1..9）；晚自习不分学科、不占格子。
页面每 30 秒重算一次「今天那一列」与「当前这一节」的高亮。

**时间以服务端为准**：加载时先 `GET /timetable/now` 校时，记下 `epochMs` 与当时的本地单调时钟，
之后按"服务端时间 + 已流逝时长"推进；接口失败才退回本机 `new Date()`。
时分一律走 `getUTCDay()`/`getUTCHours()` 再手动加 8 小时（`SHANGHAI_OFFSET`），
所以浏览器时区设成什么都不影响高亮（作息本来就是北京时间）。
页面从后台切回前台（`visibilitychange`）会重新校一次时，应对笔记本休眠唤醒后时钟偏移。

**`timetable.json` 里还有 `bells: {week, sat}`** 两份作息（与页面硬编码的 `WEEK_BELL`/`SAT_BELL` 内容一致）。
服务端 `utils/Timetable.kt` 读这份判断"现在是否正课"，页面加载时也用 `adoptBells()` 覆盖自己那份
（JSON 缺失或格式不对就保留硬编码，保证不白屏）——改作息请改 JSON，页面和服务端同时生效。

**正课时段自动关闭视频模块与小游戏**：`Server.kt` 起一个 30 秒轮询的协程调 `VideoGate.followTimetable()`，
正课（上午 + 下午 9 节，科目为「体育」「自习」的不算）期间把 `VideoGate.open` 置 false，
课间 / 早自习 / 晚自习 / 周日恢复 true。切换由 `ClassGate` 把门：只有"阶段"变化才动手。
**只关这两个娱乐模块，不关整个服务器** —— 聊天、课表、文件、音乐照常可用；`Control.state`（`/start`、`/exit`）
仍是全局手动开关，课表不再碰它。

**Play 与 Video 共用同一份开关**（`VideoGate`）：不另立一套状态，`/openVideo` 放行的就是
「现在可以娱乐」，两边的课表判定、手动覆盖、control 豁免完全同步。

关闭期间：`/video` 及所有视频接口返回 403 JSON（`{"error":"现在是正课时间，视频模块已关闭"}`），
`/resources/video/*` 整页 302 到课表页。小游戏同理：`/play`、`/play/uno` 等入口与 `/play/ws`
返回 403 JSON（`{"error":"现在是正课时间，小游戏已关闭"}`），`/resources/play/*` 整页 302 到课表。
**已经在玩/在看的人**靠前端自救：`common.js` 与 `play/play.js` 每 20 秒（以及切回标签页时）分别请求
`GET /videoStatus`、`GET /playStatus`（都永远可达、`no-store`，返回 `{"open":true|false}`，判据同源），
看到 `false` 就 `location.replace('/resources/timetable.html')` 整页跳走（游戏页跳走前先断开 WS）。

**control 用户不受限制**：`Control.allowed()` 白名单里的 IP（与 `/canControl`、取流限速是同一份）
即使在正课期间也能正常打开视频页、游戏页与各自的接口，`GET /videoStatus` 与 `GET /playStatus`
对他们恒回 `{"open":true}`，免得页面被自己的轮询踢走。判据集中在 `VideoGate.availableTo()`，
拦截器与两个状态接口共用它。手动关闭也不影响这条豁免 —— 关完之后自己还得能进去验证效果。

**手动开关（三态，视频与小游戏共用）**：`VideoGate.manualOverride` 决定手动覆盖：

| 值 | 端点 | 含义 |
|---|---|---|
| `null`（默认） | `/autoVideo` | 跟随课表，由 `VideoGate.open` 说了算 |
| `true` | `/openVideo` | 正课期间也放行普通用户（视频 + 游戏一起开） |
| `false` | `/closeVideo` | **即使非正课也挡住普通用户**（视频 + 游戏一起关） |

手动状态**优先于课表**判定的结果，且**只到下一次上下课切换为止** —— 课表阶段一变
`VideoGate.followTimetable()` 就把它清回 `null`，避免一次手动操作一直留着（放行忘关，
或课间关了、下节课还想按课表走却恢复不了）。

早先只有"手动放行"一个标记，所以 `/closeVideo` 在**非正课期间什么也做不了**：课表门本身
开着，清掉放行标记后仍然是开的，想临时关掉视频只能去改课表。现在两个方向都能覆盖，
并多了 `/autoVideo` 立刻回到自动判定（否则只能干等到下次上下课）。

`/openVideo`、`/closeVideo`、`/autoVideo` 都走 `control` 鉴权，返回纯文本
（如 `Video manually closed`、`Video follows the timetable again`）。
`/control/status` 的 `video` 字段因此拆成三项：`open`（课表怎么判）、
`manual`（`auto`/`open`/`closed`）、`available`（普通用户实际能不能看）。

## Environment（浏览器能力检测）

`/environment`（auth）跳转 `environment.html`。这一页用**当前浏览器**真跑一批能力探测，
分组展示「✓ 可用 / ✗ 不可用 / · 信息」，并给出可一键复制的 JSON 结果（`{generatedAt, url, userAgent, summary, groups}`）。

**每行都有一个「是否影响本项目」标签**，这是读结果的关键：`本项目在用` / `约定避开` / `无关`。
红叉多不代表有问题 —— Chrome 80 缺失的 `:has()`、`dvh`、`replaceAll` 之类本项目根本没用到，
恰好是 CLAUDE.md 里写明"不准用"的（如 flex gap），报 ✗ 完全是预期的。真正要处理的只有
顶栏那句「影响本项目且不可用：n 项」，它统计的正是 `本项目在用` 且 ✗ 的项；这些行会额外标红加粗。
JSON 里对应 `summary.depFail`，每项还有 `use` 字段。

检测项分八组，都是本项目实际依赖、或升级浏览器时容易踩到的能力：

- **存储**：Cookie 读写、localStorage、sessionStorage、IndexedDB、BroadcastChannel 收发、
  Cache Storage、存储配额估算。隐私模式下 localStorage / IndexedDB 常常直接抛错，
  这也是 `page-store.js` 不用 localStorage 的原因。IndexedDB 现在**是本项目在用的**
  （`lib/idb-store.js`），不可用时那些缓存全部静默退化为内存、页面功能不受影响，只是刷新后不再保留。
- **缓存与图片**：这一组回答同一个问题 —— 同一张图第二次还要不要重新下载。
  探测图是随包发布的 `/resources/lib/img/probe.png`（96×96、约 25KB，故意做成压不动的噪声，
  体积够大才量得准）。判据是 Resource Timing 的 `transferSize`：**0 表示这次没有发生网络传输**；
  别用 Network 面板的 `fromDiskCache`，CDP 对子资源经常报 false 但服务端计数不涨。
  八项分别是：① 图片二次加载走缓存（先 `fetch(cache:'reload')` 强制回源一次，再用 `<img>` 普通加载
  同一地址，第二次传输 0 字节才算命中）；② 服务端下发的缓存头（读 `Cache-Control`/`Last-Modified`/`ETag`，
  有 `max-age>=1` 且没有 `no-store`/`no-cache` 才算强缓存）；③ 条件请求回 304（拿 `Last-Modified`
  作 `If-Modified-Since` 再请求一次，期望 304 且无响应体）；④ `fetch(cache:'force-cache')`；
  ⑤ `HTMLImageElement.decode()`；⑥ `loading`/`decoding` 属性（聊天图片列表靠它懒加载省内存）；
  ⑦ `caches.match()`；⑧ sessionStorage 能否写下 256KB 快照（video 页用它存标签页 ID，把
  IndexedDB 快照按标签页隔开）。
  这一组在 DevTools 勾了 Disable cache 时，①④ 会如实报 ✗ —— 那不是页面坏了，是浏览器在按
  `no-store` 处理一切请求。`/resources` 下的图片与 JS/CSS 都走 `max-age=604800, must-revalidate`，
  所以 ①②③ 三项在正常情况下都应是 ✓。改完 JS/CSS 若担心浏览器还在用旧的，用设置页的
  「强制刷新 JS/CSS」按钮（`fetch(cache:'reload')` 强制回源，不受 max-age 影响）。
- **网络**：fetch、XMLHttpRequest、WebSocket、EventSource、ReadableStream、AbortController、
  sendBeacon、`performance` 的 `navigation.type`（video 页据此判断是不是后退回来的，决定要不要复用快照）、
  `history.replaceState`、`scrollTo({behavior})`。
- **媒体与图形**：Canvas 2D、`canvas.toDataURL`（真画一个 2×2 红块再导出 PNG）、`playbackRate` 可写、
  MediaSource、H.264 / HEVC / AV1 的 `canPlayType`、Web Audio、FileReader、`URL.createObjectURL`、全屏 API。
- **输入与交互**：PointerEvent、`setPointerCapture`、TouchEvent、`pointer: coarse`、WheelEvent。
- **CSS**：自定义属性、**flex 容器的 gap**（真建一个 `display:flex;gap:10px` 的盒子量两子盒间距 ——
  只查 `CSS.supports('gap','1px')` 不可靠，仅支持 grid gap 的浏览器也返回 true）、inset、aspect-ratio、
  accent-color、backdrop-filter、color-scheme、dvh、clamp/min/max、sticky、overscroll-behavior、
  `:is()/:where()`、`:has()`、`:focus-visible`、Grid、scroll-behavior、`env(safe-area-inset-*)`。
- **JavaScript 运行时**：Promise、class、可选链 `?.` 与 `??`（Chrome 80 是第一版支持的稳定版）、
  replaceAll、`Array.prototype.at`、Object.hasOwn、structuredClone、WeakRef、Intl.Segmenter、globalThis、
  queueMicrotask、Intersection/ResizeObserver、TextDecoder/TextEncoder。语法类用 `new Function(src)` 探。
- **运行环境**：协议与主机、`isSecureContext`、`navigator.clipboard`、`document.execCommand('copy')`、
  Service Worker、visibilityState、`prefers-color-scheme`、`prefers-reduced-motion`、`navigator.onLine`、
  `navigator.userAgentData`、`devicePixelRatio`。

页面本身刻意用最保守的写法（ES5、不用 flex gap / inset / `:has()`，CSS 用 `> * + * { margin-left }`）：
它要告诉用户"当前浏览器缺什么"，自己用的新语法越多，越可能压根跑不起来。
异步项有 2.5 秒超时兜底，标为「· 信息」并注明"超时未响应（可能被浏览器限制）"。
复制优先 `navigator.clipboard`，非安全上下文（局域网 http）退回去 `execCommand('copy')`。

**结果会留档**：每轮检测结束把报告写进 IndexedDB（`kv` 表，键 `env_report`），页面顶部随即显示
「上次检测：<时间>（<地址>）」，并逐项对比上一次的结论 —— 只在"明确可用 ↔ 明确不可用"之间比，
「· 信息」这类未知项不参与，避免噪声。新坏的项会用红色列出条数与名称（新的不可用比旧的不可用更值得注意），
修好的项另起一行。想重置基准就点"重新检测"跑两次，或清掉该键。

## 浏览器端缓存（IndexedDB）

前端有一层纯本地的缓存，封装在 `lib/idb-store.js`（挂 `window.IdbStore`），库名 `localserver`、
版本 2，五张表：`kv`（通用键值，带可选过期时间）、`chatHistory`（按会话+日期存聊天记录）、
`aiConvs`（按会话 id 存 AI 对话）、`progress`（按 `bvid|cid` 存播放进度）、
`imgBlobs`（按内容哈希文件名存图片字节）。

**它不是数据权威**：页面一律"先画本地副本、再拉服务端覆盖"，服务端永远赢；接口失败时保留本地副本
而不是白屏，用户至少还能看到上次的内容。所有调用都做了兜底 —— 隐私模式下 `indexedDB.open`
可能既不 success 也不 error（卡在 onblocked），故有 1.5 秒超时；超时或报错就整体退化为内存 Map，
页面照常工作，只是刷新后不保留。**任何业务逻辑都不能依赖"缓存里一定有"**。

| 页面 | 缓存内容 | 键 | 过期 / 上限 |
|---|---|---|---|
| `chat.html` | 每个会话（群聊某天 / 某个私聊对象）的消息列表，**含图片消息**（存的是 `ImageRef:/img/<sha256>.<ext>` 这行引用本身，图片字节在 `imgBlobs`） | `chatHistory`，`<targetuser 或空>|<yyyy-MM-dd>` | 按 `savedAt` 最多留 60 个会话 |
| `chat.html` | 「缓存图片」面板的列表 + 所有聊天图/缩略图/**头像**的字节 | `kv:pictures`、`imgBlobs`，键就是 `<sha256>.<ext>` | 列表无 TTL（每次打开都用服务端那份覆盖）；字节永不过期（名字即内容），最多留 240 张，单张 >6MB 不存。头像与消息图共用这一份：`avatarNode()` 走同一个 `paintImg()`，命中时连 `/img` 请求都不发，没命中才回源并补存 |
| `ai.html` | 会话列表、每个会话的消息 | `kv:ai_conv_list`、`aiConvs:<convId>` | 列表 24 小时；消息最多留 40 个会话；**匿名会话不缓存** |
| `video/watch.html` | 播放进度（`t`/总时长/标题/封面/分P） | `progress`，`<bvid>|<cid>` | 看完（距结尾 <30 秒）或不足 5 秒不记；进页面若有记录且在 5 秒~结尾 30 秒之间，播放器左下浮出「上次看到 xx:xx / 继续播放 / 从头开始」 |
| `video/index.html`、`search.html` | 推荐流 / 搜索结果快照 | `kv:video_feed@<tabId>`、`kv:video_search@<tabId>` | 30 分钟；按标签页隔离，后退回来直接照原样重画、不重新请求 |
| `music.html` | 歌词 | `kv:lyrics:<songId>` | 30 天（歌词基本不变）；**歌曲直链不缓存**，签名会过期 |
| `environment.html` | 上一次的检测报告 | `kv:env_report` | 无（只留一份，用来对比） |

几个容易踩的点：

- **video 快照的 `@<tabId>`**：早期用 sessionStorage，天然按标签页隔离。换成 IndexedDB 后是
  全源共享的，两个标签页先后进视频页会互相覆盖对方的后退快照，故把标签页 ID 拼进键里
  （标签页 ID 本身仍存 sessionStorage —— 它天生就是"这个标签页"的语义）。列表快照只用于后退恢复，
  所以设了 30 分钟 TTL，过期就重新请求。
- **`kv` 的过期是惰性的**：`kvGet` 读到 `expiresAt` 已过就顺手删掉并返回 null，没有定时清理线程；
  页面加载时 `IdbStore.kvPrune()` 会扫一遍清掉过期项。
- **配额**：Chrome 的清理是整库而不是按表，所以每张表都有条数上限，写入后按 `savedAt` 倒序裁掉尾巴
  （聊天 60 个会话、AI 40 个、图片 240 张）。`IdbStore.estimate()` 能读 `navigator.storage.estimate()`。
- **消息里存引用、`imgBlobs` 里存字节**：存档里的图片消息早已只是 `ImageRef:/img/<sha256>.<ext>`
  这一行短字符串（服务端把 base64 落盘并改写），所以 `chatHistory` 不会因为图片变胖。
  图片本身另存一份到 `imgBlobs`——**键就是那个哈希文件名**，同名必然同字节，于是永远不用判断过期，
  只按张数淘汰。命中时直接给 `URL.createObjectURL()`，连 HTTP 请求都不发；没命中才走 `/img/`，
  并在 `load` 事件里补存一份（此时字节已在浏览器 HTTP 缓存里，补存基本不花流量）。
  上限 240 张 / 单张 6MB：再大就不值得占配额，宁可每次都走 `/img/` 的 immutable 缓存。
- **`imgBlobs` 与 HTTP 缓存是两层，互补而非重复**：`/img` 的 `immutable` 只管"这次浏览别重下"，
  清站点数据、浏览器配额回收、或换个浏览器就没了；`imgBlobs` 是应用自己的持久层，能一起带走的是
  同一套降级语义——不可用时全部退回 HTTP 缓存，页面表现完全一致，只是首屏多几个请求。
- **删图要三处一起动**：`POST /deletePicture` 成功后，前端同时删 `imgBlobs` 的字节、内存里的
  blob URL、以及 `kv:pictures` 列表里的那一条。少删任何一处都会导致"下次打开面板先闪出已删的图"。
- **老存档的 `ImageB64:` 不写缓存**：没跑过 `/migrateImages` 的会话里，图片是内联的 data URL、
  一条就能有几 MB，这种会话由 `hasLegacyImage()` 判定后整个跳过 —— IDB 配额整库共用，
  为一份静态旧存档冒被清库的风险不值得。
- **多标签页**：库是全源共享的，`aiConvs` / `progress` 这类按 id 存的表天然不冲突；`chatHistory`
  同键写入是后写覆盖，各标签页看到的是最后一次保存的版本，功能上可接受（拉到的服务端数据才是准的）。
- 主题（`ls_theme`）与 `page-store.js` 的页面配置**没有**走 IndexedDB：前者必须首屏同步读，
  后者是几百字节的小对象，用 Cookie 反而更简单可靠。
