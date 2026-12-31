# 发布验证套件（tests/release）

完整流程、口径与边界见 [docs/RELEASE-VERIFICATION.md](../../docs/RELEASE-VERIFICATION.md)。

```bash
# 构建 + 静态门禁（不需要 Docker）
PYTHONUTF8=1 python tests/release/verify.py static

# 真实环境阶段（需要 Docker Desktop；先有候选 JAR）
PYTHONUTF8=1 python tests/release/verify.py functional --run-id <run-id>
PYTHONUTF8=1 python tests/release/verify.py reliability --run-id <run-id>

# 一条命令串行跑完（前一阶段不过就不进入下一阶段）
PYTHONUTF8=1 python tests/release/verify.py all

# 生成/刷新报告与签核校验
PYTHONUTF8=1 python tests/release/verify.py report --run-id <run-id>
```

- 判定清单：`gates.json`
- 报告/签核逻辑：`report.py`、`verify.py`（单测：`python -m unittest discover -s tests/release -p "test_*.py"`）
- 签核模板：`waiver.template.json`
- 证据目录：`.loop/release/<run-id>/`（git 忽略，不要提交口令）

本套件只复用已有真实环境脚本，不把未执行/短时测试写成通过。
