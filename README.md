# Doc Canvas

**把资料、想法和关系，整理成一张可以无限展开、也能随时让 AI 帮你搭建和修改的知识画布。**

![version](https://img.shields.io/badge/version-1.0.0-2f6feb)
![license](https://img.shields.io/badge/license-MIT-2ea44f)
![platform](https://img.shields.io/badge/platform-Windows%20%7C%20Linux%20%7C%20Docker-6e7781)
![AI](https://img.shields.io/badge/AI-Agent%20%2B%20RAG-d97706)

[在线体验](https://doccanvas.tech) ·
[下载发布包](https://github.com/otmyyds/canvas_-ai/releases) ·
[快速开始](#快速开始) ·
[配置说明](#配置说明)

官方仓库：[Gitee](https://gitee.com/buxiangzuoti/canvas_-ai) · [GitHub](https://github.com/otmyyds/canvas_-ai)  
在线站点：<https://doccanvas.tech>（免注册在线体验版，画布定期清理，重要内容请导出备份）

![Doc Canvas 逻辑图画布](./assets/readme/01-canvas.png)
<sub>Doc Canvas 画布界面：逻辑图布局、节点连线、属性面板与 AI 助手。</sub>

Doc Canvas 是一个开源的个人知识画布工具，基于 **Next.js + tldraw + Spring Boot** 构建。你可以手动用节点和连线梳理思维导图、逻辑图和流程图，也可以直接告诉 AI 想要什么，让它帮你生成大纲、拆解分支、整理结构、总结资料并绘制到画布上。

支持两种使用形态：

- **轻量便携版（Lite）**：解压即用，本地 SQLite 存储，不需要安装 Java、Node 或数据库，专注纯粹的画图与本地项目管理。
- **完整 AI 版**：基于 PostgreSQL + Redis + 对象存储，解锁 AI 助手、资料检索（RAG）和只读分享能力，支持 Docker 一键部署或源码运行。

## 功能亮点

### 1. 灵活的画布与布局

- **多种组织形式**：支持逻辑图（一级分支左右分列，适合大图）、树形图（径向辐射，支持记忆手动调整过的位置与尺寸）、流程图（自动按层级分层排布），以及自由文本、手绘图形、箭头和图片。
- **顺手的节点宽度**：打字时宽度随文字自然贴合增长（默认上限 300px），短文字不留多余空白；鼠标悬停在节点左右边缘即可拖动改宽，手动设定的宽度不设上限，并优先于自动尺寸。
- **结构化管理**：支持节点折叠/展开、同级排序、一键「整理」把手绘图形和箭头纳入结构重排，以及画布封面自定义、多窗口版本冲突保护。

### 2. 为大图设计的浏览体验

- **万级节点按需加载**：画布元素按当前视野范围动态加载与卸载，结构修改通过增量补丁同步，大画布平移与编辑依然轻快。
- **全图鸟瞰导航**：左下角内置鸟瞰小地图，绘制全图节点与当前视野框（默认收起，需要时点开），支持拖框平移与点击跳转。
- **缩放与快速定位**：小地图下方配有缩放滑杆和实时比例，顶部「中心」按钮一键回到根节点视野；顶部工具栏收拢为简洁入口，也可一键隐藏。

### 3. 完整的导入与导出

- **视觉与大纲导出**：支持导出 **PNG**（高清光栅化、支持透明底）、**SVG**（矢量图）和 **Markdown**（标题大纲）。
- **项目文件导出/导入（`.doccanvas.json`）**：完整保存节点、连线、自由元素、图片、布局与相机位置。导入时可选择**新建为一张画布**或**确认后覆盖当前画布**；文件内使用脱敏序号标识而非数据库真实 ID，导入时自动分配新 ID，原画布删除后也能正常导入。
- 以上导入导出能力在**轻量版与完整版中均可用**。

### 4. AI 智能助手（完整版）

- **懂上下文的对话式助手**：每次请求先经过同步预检，AI 会先判断你是想闲聊咨询，还是要在画布上执行任务；需要先了解画布现状时，会先调用只读工具查看节点与资料再决定怎么做。
- **多步骤计划与进度可见**：复杂需求会被拆解为有序执行步骤（如先生成思维导图、再补充细节或生图），在对话流中以任务卡实时展示每一步进度、**完整的工作过程记录**和最终结果摘要，工作记录完成后也会保留，刷新或切换画布不丢失。
- **大主题分支并行生成**：面对大型主题，AI 可自动拆解为多个分支并行展开，配合语义审查自动修正结构问题，显著提升大图生成速度与质量。
- **失败自动回退，安全可控**：AI 修改画布前会保存检查点；任务失败或你主动点击中断时，画布自动恢复到任务开始前的状态。AI 运行期间画布自动锁定编辑，避免误操作冲突。
- **多轮记忆与指代理解**：后端按画布维护会话历史与滚动摘要，下一轮可以直接说“给第二个分支再补充两点”继续修改。
- **资料检索（RAG）与外部能力**：上传 PDF、Word、Excel、PPT、Markdown 等资料文件后自动解析分块与向量化，AI 生成内容时按需引用资料原文；支持联网搜索（SerpAPI）和百炼文生图。
- **安全边界清晰**：模型只通过受控工具读写，不直接接触数据库；后端对生成动作统一校验并事务落库，配有用户与全站每日 token 配额保护。

<img src="./assets/readme/03-ai-task.png" width="300" alt="AI 任务步骤与进度">
<sub>AI 助手的多步骤任务卡：实时进度、过程工作记录与结果摘要。</sub>

### 5. 工作台与分享

- 工作台支持画布搜索、按最近更新排序、封面展示与自定义封面。
- 支持账号密码登录、个人资料与密码管理；公开注册默认关闭，可按需开启。
- 完整版支持生成**带有效期（默认 7 天）的只读分享链接**，可随时撤销，方便把成果发给别人查看。

![工作台与画布封面](./assets/readme/02-workspace.png)
<sub>工作台：画布封面、搜索与最近更新。轻量版保留同一套画布体验。</sub>

## 版本与下载

发布压缩包统一放在 [GitHub Releases](https://github.com/otmyyds/canvas_-ai/releases)（[Gitee 仓库](https://gitee.com/buxiangzuoti/canvas_-ai)为国内源码镜像，不单独托管发布包）：

| 版本 | 发布文件 | 运行方式 | 数据存储 | 说明 |
|---|---|---|---|---|
| Windows 轻量版 | `DocCanvas-Lite-Windows.zip` | 解压即用，内置 JRE + Node | 本地 SQLite + 本地文件 | 无 AI；支持画布图片上传与完整导入导出 |
| Linux 轻量版 | `DocCanvas-Lite-Linux.tar.gz` | 解压即用，内置 JRE + Node | 本地 SQLite + 本地文件 | 同上 |
| Linux Docker 完整版 | `DocCanvas-Docker-Linux.tar.gz` | Docker Compose 一键启动 | PostgreSQL + Redis + RustFS | 完整 AI 与分享能力 |
| 源码 | 仓库源码 | JDK 21 + Maven + Node.js 20+ | PostgreSQL + Redis + RustFS | 完整 AI 能力，适合二次开发 |

## 快速开始

### Windows 轻量版

1. 下载 `DocCanvas-Lite-Windows.zip`，解压到一个可写目录（例如 `D:\DocCanvas-Lite`，不要放在 `C:\Program Files` 下）。
2. 双击 `start.bat`。首次启动初始化数据库约需 15–30 秒，启动窗口会显示进度，请勿关闭。
3. 浏览器自动打开 `http://127.0.0.1:6001`，按提示创建本地管理员即可使用。
4. 日常脚本：`stop.bat` 停止、`backup.bat` 备份、`restore.bat` 恢复。

如果 6001 端口被占用，可以指定端口启动：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -FrontendPort 13000
```

数据和图片、备份都放在程序目录的 `data/` 中；修改同目录的 `config.env` 可覆盖默认配置（删掉行首 `##` 后修改值，重启生效）。

### Linux 轻量版

```bash
tar -xzf DocCanvas-Lite-Linux.tar.gz
cd DocCanvas-Lite-Linux
./start.sh
```

浏览器访问 `http://127.0.0.1:6001`，首次进入创建本地管理员（预填 `admin@doccanvas.com` / `DocCanvas123`，可修改后再创建）。日常命令：`./stop.sh` 停止、`./backup.sh` 备份、`./restore.sh` 恢复。

### Linux Docker 完整 AI 版

前置条件：Linux x86_64，已安装 Docker 与 `docker compose`。

1. 解压发布包并进入目录：

```bash
tar -xzf DocCanvas-Docker-Linux.tar.gz
cd DocCanvas-Docker-Linux
```

2. 按需编辑 `config.env`（`##` 为注释，取消注释即可覆盖默认值）：
   - 使用 AI 需填写 `BAILIAN_API_TOKEN` 或 `GPT_API_KEY` 等密钥；不配密钥也能使用基础画布。
   - `JWT_SECRET` 留空时 `start.sh` 会自动生成并持久化。
3. 执行 `./start.sh` 启动（首次会拉取镜像并构建，耗时几分钟），浏览器访问 `http://127.0.0.1:6001/app`。
4. 开发默认账号：`admin@doccanvas.com` / `DocCanvas123`，登录后请尽快修改密码。
5. 日常命令：`./stop.sh` 停止、`./logs.sh` 查看日志。数据保存在 Docker 卷中，升级前请勿执行 `docker compose down -v`。

### 源码运行（开发者）

前置条件：JDK 21、Maven、Node.js 20+、Docker。

```bash
# 1. 复制环境变量模板，并填写 64 位十六进制 JWT_SECRET（可用 openssl rand -hex 32 生成）及模型密钥
cp .env.example .env

# 2. 一键启动（自动启动依赖容器、后端和前端；Windows 使用 .\run-all.ps1）
bash run-all.sh
```

Windows 下也可以分开单独启动（会自动加载 `.env` 与系统环境变量中的密钥）：

```powershell
.\run-backend.ps1    # 启动后端，默认 dev profile，端口 6002
.\run-frontend.ps1   # 启动前端，端口 6001
```

手动启动方式：

```bash
docker compose -f infra/docker-compose.yml up -d
mvn -f backend/pom.xml -Dspring-boot.run.profiles=dev spring-boot:run
npm --prefix frontend install
npm --prefix frontend run dev -- -p 6001
```

访问地址：
- 前端：<http://localhost:6001/app>
- 后端健康检查：<http://localhost:6002/actuator/health>
- RustFS 控制台：<http://localhost:9001>

`dev` profile 会自动初始化本地演示账号 `admin@doccanvas.com` / `DocCanvas123`（仅 `dev` 环境创建），部署到公网请务必修改。

![完整 AI 版登录页](./assets/readme/05-login.png)

## 配置说明

所有环境变量与默认值说明见 [.env.example](.env.example) 和 [application.yml](backend/src/main/resources/application.yml)。发布包中的 `config.env` 规则一致：行首带 `##` 表示使用默认值，删除 `##` 修改等号后的值即可覆盖，修改后重启生效。

### 常用配置

| 变量 | 默认值 | 说明 |
|---|---|---|
| `JWT_SECRET` | 无（Docker/轻量版自动生成） | JWT 签名密钥，64 位十六进制字符串 |
| `BAILIAN_API_TOKEN` | 空 | 百炼 DashScope 密钥，填写后对话、向量化、文生图均可使用 |
| `GPT_API_KEY` / `GPT_BASE_URL` | 空 | OpenAI 兼容接口密钥与地址；文生图仍需百炼接口 |
| `AI_MODEL_PLANNER` | `qwen-plus` | 对话与计划使用的模型名（另有预检、分支等细分配环境变量可覆盖） |
| `EMBEDDING_MODEL` / `EMBEDDING_DIMENSIONS` | `text-embedding-v3` / `1024` | 向量化模型与维度；改维度需同步数据库向量列并在资料面板重建索引 |
| `SERPAPI_API_KEY` | 空 | 可选，启用联网搜索 |
| `FRONTEND_PORT` / `SERVER_PORT` | `6001` / `6002` | 前端 / 后端监听端口 |
| `REGISTRATION_ENABLED` | `false` | 是否开放公开注册 |
| `SHARE_TTL_DAYS` | `7` | 只读分享链接默认有效天数 |
| `AI_LAYOUT_RADIAL_MAX_NODES` | `40` | 树形图（径向布局）允许的最大节点数，超出后建议使用逻辑图 |
| `AI_CHECKPOINT_MAX_BOARD_NODES` | `5000` | 允许执行 AI 计划的画布规模上限（节点数与连线数之和） |
| `PROJECT_JSON_MAX_IMAGES` / `PROJECT_JSON_MAX_BYTES` | `10` / `83886080` | 项目 JSON 允许内嵌的图片数量上限与文件最大字节数（默认 80MB） |

不配置任何模型密钥时画布功能仍可正常使用；设置 `AI_ENABLED=false` 可以完全隐藏 AI 入口。

## 技术栈与架构

| 层 | 技术 |
|---|---|
| 前端 | Next.js 15 · React 19 · TypeScript · tldraw 3 · Tailwind CSS · Zustand · STOMP (WebSocket) |
| 后端 | Java 21 · Spring Boot 3.5 · Spring Security · Spring Data JPA · Spring AI 1.0 · Flyway |
| 数据与存储 | PostgreSQL + pgvector / SQLite (WAL) · Flyway 迁移 · Redis Stream · RustFS / 本地文件 |
| AI 生态 | 百炼 DashScope（对话 / Embedding / 文生图）· OpenAI 兼容接口 · SerpAPI |

```text
浏览器（Next.js + tldraw）
    │  REST（视口加载 / 增量同步） + WebSocket（任务进度）
Spring Boot
    ├─ PostgreSQL + pgvector / SQLite（结构化数据、向量索引、任务与工作日志）
    ├─ Redis Stream（AI 任务队列、资料异步向量化队列）
    ├─ RustFS / 本地文件（图片、封面、资料原件）
    └─ AI Agent 体系（预检路由 → 多步计划 → 分支并行 → 语义审查 → 统一校验落库）
```

设计上有几个坚持的原则：模型不直接写数据库，所有画布变更都经过后端解析、校验和事务处理；AI 任务有检查点回退和并发互斥保护；轻量版与完整版共用同一套代码库，通过 Spring Profile 裁剪能力。

主要目录：

- `backend/`：Spring Boot 后端（接口、领域模型、布局引擎、AI Agent、异步队列、Flyway 迁移）
- `frontend/`：Next.js 前端（画布编辑器、AI 对话与任务面板、导入导出、工作台与分享页）
- `infra/`：开发环境 Docker Compose 配置
- `scripts/`：Windows/Linux 轻量版与 Docker 发布包构建脚本
- `dist/`：本地打包输出目录（不纳入 Git）

## 使用注意与限制

- **AI 大图上限**：为保护回滚性能，AI 计划默认只接收「节点数 + 连线数」不超过 5000 的画布，单次生成动作默认最多新增 80 个节点（均可通过环境变量调大）。手动编辑画布不受 AI 检查点上限约束。
- **AI 执行期间画布保护**：AI 计划执行或回滚期间，画布暂时不可编辑（浏览不受影响），任务结束自动恢复。
- **协作定位**：面向个人自托管与单实例部署，暂不支持多人实时协同编辑。
- **导入格式**：项目导入支持 `.doccanvas.json` 格式，暂不支持直接导入 `.xmind` 等第三方格式。
- **公网安全**：公网部署请务必修改默认管理员密码与 `JWT_SECRET`，并谨慎开启 `REGISTRATION_ENABLED`。浏览器会拦截部分系统保留端口（如 6000），请使用默认的 6001/6002 或其它安全端口。

## 开发与测试

```bash
# 后端测试（部分用例使用 Testcontainers，需要 Docker）
mvn -f backend/pom.xml test

# 前端检查
npm --prefix frontend run typecheck
npm --prefix frontend run test
npm --prefix frontend run lint
npm --prefix frontend run build
```

仓库还内置了 10k 节点造数与性能基准脚本，方便测试大画布表现：

```bash
npm --prefix frontend run bench:seed
npm --prefix frontend run bench:10k
```

构建发布包：

```powershell
# Windows 轻量版 -> dist/DocCanvas-Lite-Windows.zip
.\scripts\build-lite-windows.ps1
```

```bash
# Linux 轻量版 -> dist/DocCanvas-Lite-Linux.tar.gz
bash scripts/build-lite-linux.sh

# Linux Docker 完整 AI 版 -> dist/DocCanvas-Docker-Linux.tar.gz
bash scripts/build-docker-linux.sh
```

<details>
<summary>轻量版备份、恢复与 PostgreSQL 迁移</summary>

轻量版提供本地数据管理脚本：

- `backup.bat` / `./backup.sh`：备份 SQLite 数据库和 `storage/`（不含 `jwt.secret`、日志和运行进程文件），执行前请先停止程序。
- `restore.bat` / `./restore.sh`：覆盖数据库和存储，恢复前会自动生成一份 `pre-restore` 备份。
- `migrate-pg-to-sqlite.bat` / `./migrate-pg-to-sqlite.sh`：将完整版 PostgreSQL 数据一次性迁移到轻量版 SQLite。目标库已有数据时需加 `-Force` / `--force`；按表校验行数，失败整体回滚；不迁移图片、封面和 AI/RAG 数据。跨设备搬移单张画布也可以直接用画布内的「项目 JSON 导出/导入」。

</details>

## 反馈

欢迎通过 [GitHub Issues](https://github.com/otmyyds/canvas_-ai/issues) 或 [Gitee Issues](https://gitee.com/buxiangzuoti/canvas_-ai/issues) 反馈问题、提出建议，也欢迎提交 PR。提交代码前请先跑一遍上面的测试命令。

## License

MIT License，见 [LICENSE](LICENSE)。

感谢 [tldraw](https://github.com/tldraw/tldraw)、Spring AI、Next.js 等开源项目。本项目基于 tldraw 构建，使用时请遵守其许可证要求并保留画布上的 tldraw 标识。
