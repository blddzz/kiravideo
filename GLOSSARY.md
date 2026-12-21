# KiraVideo

一个面向创作者与观众的视频平台，涵盖视频投稿与发布、片源上传、自适应播放，以及基于原始字幕的摘要章节与单视频问答。

## Language

### Identity & Access

**User**:
在平台完成注册的身份主体，拥有唯一用户名，可作为 **Author** 管理自己的 **Video**，或作为已登录 **Viewer** 发起 **Question**。
_Avoid_: Account, 账号主体

**Author**:
创建并拥有某个 **Video** 的 **User**，享有该 **Video** 的 **Draft** 预览、**Source File** 上传、元数据编辑、发布、下架、删除以及 **Processing Task** 诊断权限。
_Avoid_: Owner, Creator, Uploader, 拥有者, 创作者

**Viewer**:
浏览或观看 **Video** 的人，可以是未登录的匿名访客，也可以是已登录的 **User**。
_Avoid_: Visitor, Guest, 游客

### Video & Catalog

**Video**:
平台的核心内容单元，聚合标题、简介、可见性状态以及关联的 **Source File**、**Cover**、播放流、**Subtitle Track** 和 **AI Summary**。
_Avoid_: Submission, 投稿, 作品

**Draft**:
**Video** 的非公开可见性状态，仅其 **Author** 可见；新建的 **Video** 均处于此状态，对 **Published** 视频执行下架操作也会退回此状态。
_Avoid_: Unpublished（下架是动作，不是独立状态）

**Published**:
**Video** 的公开可见性状态，对所有 **Viewer** 可见并进入 **Catalog**；仅当播放就绪后，才可由 **Author** 手动发布。
_Avoid_: Live, Public

**Deleted**:
**Video** 的不可逆终态；一旦进入此状态，任何 **Viewer**（包括 **Author**）均不可再访问该 **Video** 及其关联内容。
_Avoid_: Archived, Inactive

**Catalog**:
面向所有 **Viewer** 展示 **Published** 状态 **Video** 的公开浏览与检索列表，支持关键词匹配和带可用 **Subtitle Track** 筛选。
_Avoid_: Feed, Home, Discover, 首页, 发现

**Creator Studio**:
仅面向 **Author** 展示其本人名下所有未 **Deleted** 的 **Video**（含 **Draft** 与 **Published**）的管理列表。
_Avoid_: Owned List, My Videos, 作品列表, 投稿管理

**Cover**:
代表 **Video** 的静态预览图，分为创建时可选上传且不可修改的自定义封面（优先展示）与转码后自动提取的生成封面。
_Avoid_: Thumbnail, Poster, 缩略图

### Upload

**Source File**:
**Author** 为 **Video** 上传并校验通过的原始视频文件；每个 **Video** 最多绑定一份，一经绑定不可替换。
_Avoid_: Raw Video, Original File, 原始视频

**Upload Session**:
将一份 **Source File** 按 **Upload Part** 上传至特定 **Video** 的有生命周期、可幂等续传的传输过程；同一 **Video** 同一时刻最多存在一个进行中的 **Upload Session**，且最终最多只有一个成功绑定片源。
_Avoid_: Upload Job, Upload Task

**Upload Part**:
**Upload Session** 中按固定大小切分的单个字节块，用于支持断点续传与缺失重传。
_Avoid_: Upload Segment, Chunk, 上传切片

### Media & Processing

**Media Variant**:
同一 **Video** 转码产出的单一清晰度播放档位，由一系列按时间顺序排列的 **Media Segment** 组成。
_Avoid_: Rendition, Level, Quality, 清晰度

**Media Segment**:
隶属于某个 **Media Variant**、按固定时长切分的单个可播放视频切片。
_Avoid_: HLS Part, Video Chunk, 视频分片

**Playback Session**:
为具备访问权限的 **Viewer** 签发的有时效播放入口，用于在有效期内访问 **Video** 的各档位 **Media Variant** 与 **Media Segment**。
_Avoid_: Stream Token, Play URL

**Processing Task**:
围绕 **Video** 执行的后台异步处理单元，仅包含转码（Transcode）、语音转写（Transcribe）、摘要与章节生成（Summarize）及字幕检索索引（Index Subtitles）四种领域作业，用于推进各项 **Readiness Stage**。
_Avoid_: Job, Worker Job, Background Job

**Readiness Stage**:
衡量 **Video** 四项产品能力各自就绪状态的独立维度，包括播放（Playback）、字幕（Subtitles）、摘要与章节（Summary）和单视频问答（Q&A）；四项彼此解耦，进入 **Published** 仅依赖播放就绪。
_Avoid_: AI Ready（笼统统称，易混淆摘要与问答）

### Subtitles & AI

**Subtitle Track**:
单次语音转写产出的完整、不可变的 **Subtitle Segment** 有序集合；每个 **Video** 当前最多指向一版生效的 **Subtitle Track**，若视频无人声则进入无语音终态，不生成 **AI Summary** 且不支持 **Question**。
_Avoid_: Subtitle Version, Transcript, Captions, 字幕版本

**Subtitle Segment**:
隶属于 **Subtitle Track**、带精确起止时间戳的单条原始字幕文本，是 **Chapter** 跳转与问答 **Evidence** 的最小锚定单元。
_Avoid_: Caption, Line, Clip, 字幕行

**AI Summary**:
绑定到特定 **Subtitle Track** 的视频全文概括与有序 **Chapter** 列表。
_Avoid_: Overview, Digest

**Chapter**:
**AI Summary** 中的主题分段，每条均锚定到某条原始 **Subtitle Segment** 的起始时间以支持精确跳转。
_Avoid_: Section, Bookmark, Timestamp

**Question**:
已登录的 **User** 作为 **Viewer** 针对单个可见 **Video** 发起的单轮、无对话历史提问，回答必须以 **Evidence** 为依据。
_Avoid_: Chat, Prompt, Conversation

**Evidence**:
随 **Question** 回答一并返回、经核验归属于当前 **Subtitle Track** 的原始 **Subtitle Segment** 集合；若视频字幕不足以支撑回答，则返回“证据不足”作为正常业务结果。
_Avoid_: Citation, Reference, 引用

**Question Quota**:
在线 **Question** 的两层使用上限。所有 **User**、**Video** 和 API 实例共享短时令牌桶，每个 **User** 另有跨视频独立统计的小时额度。
_Avoid_: Rate Limit, AI Credits
