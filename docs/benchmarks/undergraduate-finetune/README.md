# 高数和线代手写公式微调实验

**保留 v16，未发布新 APK。** 在 128 条真人手写笔迹上，微调前后的整式准确率均为 57.03%。7 条原始 LaTeX 输出发生变化，其中 1 条改对，1 条改错。两版都识别错误的有 54 条。双侧精确 McNemar 配对检验的 p 值为 1。

| 测试组 | 样本 | v16 模型正确 | 微调后正确 | 改对 | 改错 |
|---|---:|---:|---:|---:|---:|
| 多列矩阵 | 32 | 11 | 12 | 1 | 0 |
| 长公式 | 32 | 16 | 16 | 0 | 0 |
| 三角函数 | 32 | 21 | 21 | 0 | 0 |
| 上下标 | 32 | 25 | 24 | 0 | 1 |
| 合计 | 128 | 73 | 73 | 1 | 1 |

其中 96 条此前未用于本项目评测，正确数从 62 变为 61。32 条矩阵均来自历史回归样本。本轮训练、验证、测试三个集合之间没有重复的笔迹坐标、标注序列或样本编号。

逐条对照发现，样本 `2a256c96eb6674c8` 是一个三阶旋转矩阵，微调纠正了第三列中两个被误读为 θ 的零。样本 `eb8854530dcc7e7f` 的 `\partial_{i}` 却丢失了下标关系，变成了 `\partial i`。各条记录的编号、笔迹摘要和判定结果见 [results.json](results.json)。

## 数据和训练

来源为 Google LLC 的 MathWriting 2024 真人手写分区（CC BY-NC-SA 4.0）。按公式记号筛选与本科高数、线代相关的表达式，无法确认书写者的国家或课程背景。每组从官方 TRAIN、VALID、TEST 分区分别抽取 512、16、32 条，共 2,048 条训练笔迹、64 条验证笔迹、128 条测试笔迹。按多列矩阵、长公式、三角函数、上下标依次归类。三角函数组按函数名片段筛选，也包含反三角函数和双曲函数等。上下标组每条至少有两个上下标标记。完整笔迹仅保存在本地。

原始模型已在 MathWriting 上训练过。本轮只微调符号和结构两个输出层，共 220,990 个参数。保留 v16 Q8 编码器和解码器主干，以全遮盖、65% 和 30% 随机遮盖提取特征。对两个输出层分别使用 AdamW 微调 8 轮，在交叉熵和 focal loss 两种方案的训练轮次中，按验证集重新量化后的交叉熵选择权重。下表的损失只用于选模型。导出后已经核对，两个输出矩阵均有变化，其余层权重和图结构保持不变。

| 输出层 | 训练位置数 | 损失函数 | 轮次 | 原验证损失 | 微调后验证损失 |
|---|---:|---|---:|---:|---:|
| 符号 | 67447 | focal | 4 | 0.36779 | 0.35222 |
| 结构 | 67355 | focal | 5 | 0.11822 | 0.10751 |

## 更长的公式

长式训练组包含 18 至 40 个模型符号。主测试中的长式只到 23 个符号，无法代表更长的多重积分。模型冻结后，从 GryphOne 的 MathWriting VALID 和 TEST 数据中排除本轮样本、相同标注与笔迹，补测符合上述非矩阵长式筛选条件、至少有 24 个模型符号的样本。剩余 3 条均来自 VALID，包含两个求和式和一个偏导式。两版均为 0/3，其中有将 s 误作 5、指数作用范围不完整和嵌套下标错位的情况。这三条只作诊断，不影响发布判定。

## 对照与发布条件

开发机使用 ONNX Runtime CPU，精细模式 20 步、4 个候选，保持相同的笔迹栅格化、高数与线代两个学科包的自动选择、符号权重和候选重排。两个模型都直接读整行。这一轮未运行白板的原生排版校验、长式分段和局部重读。沿用项目的 MathML 结构匹配，全部 128 条参考式均可解析，识别失败也计入分母。本次采用的模型初筛标准为整式准确率提高至少 5 个百分点、配对检验 p < 0.05、每组最多下降 1 条。通过初筛后才进入平板端发布验证。

候选解码器大小为 7,170,032 字节，SHA-256 为 `dafdbcabfd5c944c3d16e543a5185739617c5abbf77986a6fc83c1752253ef1d`。本轮使用 PyTorch 2.7.0 CPU、ONNX 1.18.0、ONNX Runtime 1.23.2 和 NumPy 2.5.4。原模型、依赖与数据准备见[手写识别工具说明](../../../tools/handwriting/README.md)。复跑时使用 v16 的模型、词表和学科包，依次运行以下命令。

```powershell
.venv/Scripts/python.exe tools/handwriting/prepare_finetune.py
.venv/Scripts/python.exe tools/handwriting/finetune_heads.py cache
.venv/Scripts/python.exe tools/handwriting/finetune_heads.py train
.venv/Scripts/python.exe tools/handwriting/evaluate_finetune.py base --split test
.venv/Scripts/python.exe tools/handwriting/evaluate_finetune.py tuned --split test
.venv/Scripts/python.exe tools/handwriting/evaluate_finetune.py compare --split test
```
