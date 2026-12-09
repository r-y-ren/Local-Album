# 用户自选/导入模型可行性分析（2026-10-31）

> 范围：内置识别功能（人脸/场景/语义/质量/OCR 五槽位）扩展为用户可选、可导入。
> 结论先行：**可行，且约一半基础设施已经存在**；但"可选"与"可导入"是两个量级，
> 且五个槽位的开放难度差异极大。建议三期走，不要一步做"任意模型导入"。

## 一、现有积木（盘点）

| 积木 | 现状 | 对本需求的意义 |
|---|---|---|
| 多 Provider 槽位 | CapabilityRegistryV2 每槽可注册多 Provider（face: insightface/arcface/mlkit；semantic: eva02/mobileclip/concept；scene: mobilenet/启发式…），`activateProvider` + 就绪门控（下载完自动激活）完整存活 | "选择"的引擎已在，缺持久化与切换重建 |
| 模型双源注册 | ModelDescriptor：`assetFileName`（随包）+ `fileUrl`（远程下载，HuggingFaceModelSource） | "导入"缺第三源（用户本地文件），但下载/校验/落位链路可复用 |
| 存储治理 | ModelStorageManager 占用统计与清理 | 导入模型的配额/删除有现成管理 |
| 泛化模型契约 | AiPlugin/PluginManifest/FeatureSchema/TensorSpec/PluginJsonCodec（GLM OCR 在用）；配套导入向导/JSON 编辑器 UI 曾存在（v0.2.2 审计因不可达删除，git 历史可找回参考） | 声明式张量 schema = 导入格式的基础 |
| 失效与重跑 | 分析任务身份含 providerId+modelVersion；`requestStageRerun(stageId)` 按阶段重跑 | 切换模型后重分析有现成路径 |
| 推理安全网 | AccuracyPolicyRegistry（NNAPI 熔断/smoke test）、consumer 注册防驱逐竞态 | 导入模型的哑推理校验可借用 |
| 向量空间隔离 | EmbeddingCodec 按 provider/model spaceId 隔离 | 语义槽换模型不会混用旧向量 ✓ |

## 二、关键缺口

1. **激活不持久**：activeProviderId 是内存态，重启回默认（AppContainer 注册序）。
2. **切换需重建管道**：ARCHITECTURE §5.4——当前是"启动期快照"，AnalysisStageFactory 建
   plan 时解析激活 Provider。运行时切换需：evictUnusedModels → 重建管道 → 按阶段
   requestStageRerun（旧任务 scope 不匹配自然不认领）。这是核心工程点而非阻断点。
3. **无本地导入源**：需 SAF 拷贝到模型目录 + 魔数/格式校验 + 张量探测 + 哑推理。
4. **安全**：模型文件半代码（SEC-02/03 教训）；需禁 ONNX custom ops、导入包目录穿越
   校验、超时与资源限制、独立子目录便于整体回滚删除。
5. **Lite 约束**：Lite 仅 face/scene/quality 槽且自动增强 fail-closed——只开放手动
   scene/quality 的选择，不带导入。

## 三、分槽位可行性

| 槽位 | 开放度 | 原因 |
|---|---|---|
| 场景 | **高（导入首选试点）** | 契约最简单：图像分类 ONNX/TFLite + labels + 输入尺寸/归一化声明；泛化 schema 路径即可跑 |
| 语义 | **中高（限 CLIP 族）** | 双编码器配对校验（图文同维、余弦 sanity）+ 预处理契约（短边+中心裁剪）；须架构族白名单（EVA02/MobileCLIP/SigLIP…），向量空间已隔离 |
| 人脸 | **低（只开选择不开导入）** | 检测+5 点对齐+嵌入多模型链，仿射对齐是 ArcFace 族特有契约；换任意模型需重写对齐 |
| OCR | **低中（限 DB+CRNN 族）** | DB 后处理几何库调优于 DB 家族、识别属 CRNN 族；导入需声明动态维度与字典 |
| 质量 | 不建议 | 启发式为主，导入价值低 |

## 四、建议路线（三期）

- **P1 模型选择器（小，约 2-4 天）**：每槽位 Provider 列表 + 就绪态 + 激活持久化
  （DataStore）+ 切换时的管道重建与按阶段重跑提示。价值立现：人脸三组合、语义
  EVA02↔MobileCLip、场景 MobileNet↔启发式即可切换。
- **P2 标准契约导入（中，1-2 周）**：开放场景槽。导入包格式 = zip{model.onnx, labels.txt,
  manifest.json(输入尺寸/归一化/布局)}；流程 = SAF 导入→目录穿越校验→魔数校验→张量
  探测→哑推理 smoke→注册为 MODEL Provider→激活。导入向导 UI 可从 git 历史找回改造。
- **P3 CLIP 族语义导入（大，2-4 周）**：架构白名单 + 双塔配对校验 + 换模型后的语义
  索引重建提示（旧 space 向量自动失效不混用）。人脸/OCR 维持"仅内置 Provider 选择"。

完全任意的模型导入**不建议做**：无后处理契约即无正确结果；真正的任意逻辑属于扩展
插件 APK 系统（已有实验性基建，但安全审查 P0 未清，不在本期开）。

## 五、主要风险

- 错配模型产出垃圾元数据污染索引 → 导入校验 + 一键回退内置 + 按阶段重跑可清；
- 对抗性模型触发运行时缺陷 → safe 模式禁 custom ops、超时、独立目录隔离；
- 大模型导入的存储/内存压力 → ModelStorageManager 配额 + 驱逐链已有；
- 切换重建的停顿感 → 复用现有"分析重建"页交互，切换即提示排队重跑。
