# 内置模型效果评估与升级建议（2026-10-31）

> 家底：语义主模型 EVA02-CLIP-L/14-336 int8 ONNX（视觉 308MB + 文本 125MB，随包）；
> 语义备 MobileCLIP-S0 TFLite（远程下载）；场景 MobileNet-v3-Large tflite；人脸 buffalo_l
> （SCRFD 检测 + w600k_r50 嵌入）+ ArcFace 备选；OCR PP-OCRv6-small det + PP-OCRv5-mobile
> rec；质量启发式；GLM-OCR 可选远程。

## 一、中文语义差的根因（已确认）

Eva02ClipProvider 使用 **CLIP BPE 分词器**（vocab.json + merges.txt，ctx=77）——该词表
是英文 BPE，中文查询被切为无意义的字节碎片，文本编码器输出近乎随机向量。这不是模型
推理 bug，是词表能力边界；MobileCLIP 同为英文 CLIP 分词，无法幸免。

## 二、分槽位结论

| 槽位 | 评价 | 建议 |
|---|---|---|
| 语义 | **英文良好 / 中文不可用（根因如上）** | **本期升级重点**，见下 |
| OCR | PP-OCRv5/v6 代际新、中文强，v0.2.1 刚精调过 960 动态尺寸 + DB 后处理 | 不动 |
| 人脸 | buffalo_l 是 InsightFace 生态标准组合（SCRFD+w600k_r50），召回/聚类够用 | 不动（可选 ArcFace 切换已有） |
| 场景 | MobileNet-v3 ImageNet 标签，粗可用 | 可选演进：用语义模型 zero-shot 替代（省一个模型、标签可中文化），低优先 |
| 质量 | 启发式 | 不动 |

## 三、语义槽替代方案（端侧视角）

| 候选 | 中文 | 体积/参数 | ONNX | 定位 |
|---|---|---|---|---|
| **SigLIP 2（google, 2025-02）** | 多语言原生含中文 | base 86M / so400m 400M；so400m int8 ≈ 现有 EVA02 同档 | onnx-community 官方导出现成 | **均衡推荐**：中英都强，sigmoid loss 检索质量高 |
| **Chinese-CLIP ViT-B/16（达摩院）** | 原生中文（2 亿中文图文对），最强 | 188M | ModelScope/Xenova 现成 | **中文优先档**：中文最佳、英文弱于 SigLIP2 |
| Jina-CLIP-v2 | 89 语言 SOTA | 865M | 面向服务端 | 端侧过重，不推荐 |
| MobileCLIP-S0（现有） | 无 | 轻量 | 已接 | 保留为轻量英文档 |

**推荐形态：语义槽三档并存 + 用户可选**（与模型选择器需求合流）：
轻量英文 MobileCLIP / 均衡多语言 SigLIP2-so400m-int8（随包替换 EVA02 或远程下载）/
中文优先 Chinese-CLIP-B16（远程下载）。基础设施全部现成：多 Provider 槽位 +
EmbeddingCodec spaceId 按模型隔离（旧向量不混用）+ HuggingFaceModelSource 下载
+ requestStageRerun 按阶段重建语义索引 + ModelStorageManager 配额。

## 四、落地注意

1. SigLIP2 文本塔用 SentencePiece 多语言分词——需为 Provider 新写 tokenizer（现
   ClipBpeTokenizer 不可复用），这是主要新代码；
2. SigLIP2 预处理（resize+center-crop，384/224）与现有 CLIP 族一致，可复用；
3. 换模型 = 语义索引全量重建（分析重建页已有入口），首次切换提示用户；
4. **升级前建双语 golden set**（中英各 50-100 条查询 + 人工 top-10 命中判定），
   换模型前后跑对比，避免盲升；当前无任何效果评测基建；
5. 打包体积：so400m-int8 ≈400MB 与现状持平；若走"远程下载 + 用户选择"则 APK 可减
   413MB（EVA02 改为可选下载）——顺带解决 APK 1.6GB 的老问题。

参考：SigLIP2 论文/ONNX（onnx-community/siglip2-so400m-patch14-384-ONNX）、
OFA-Sys/Chinese-CLIP、ModelScope chinese_clip_ViT-B-16 ONNX、Jina-CLIP-v2（865M，排除）。

## 五、补充：训练数据过滤维度（用户关切：语义模型不应有过多内容限制）

认知澄清：CLIP 族双编码器无推理期审查/拒答层；限制来自训练数据过滤导致的概念嵌入弱化。
- open_clip LAION-2B 系（含多语言子集）：过滤最少，概念表征最完整；中文弱
- SigLIP 2：WebLI 显式 NSFW 过滤 + 去偏；中英强但概念抑制较多
- Chinese-CLIP/Taiyi：Wukong 经中文平台过滤，"违禁概念"嵌入最弱
- 无现成维护的"无审查中文 CLIP"；中文能力 × 概念覆盖是跷跷板

决策：语义槽双档并存（SigLIP2 日常档 + laion2b 多语言低过滤档），golden set 中
加入用户敏感词清单独立一组对比实测；Chinese-CLIP 保留为中文日常优先档。
