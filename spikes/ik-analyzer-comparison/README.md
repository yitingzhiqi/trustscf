# IK 与 cjk 分词对比（T610，一次性实验）

结论见 `docs/eval/rag-hard-2026-12-22.md` 的“中文分词”一节。只在云端临时容器里跑，不被任何服务依赖。

1. 按报告“怎么跑的”跑一遍 rag-eval，knowledge 与它的临时 ES 保持运行。
2. 克隆 `https://github.com/infinilabs/analysis-ik`（本次用提交 `6d2d70f`），用 JDK 25 构建：
   `mvn package -DskipTests -pl core,elasticsearch -Delasticsearch.version=9.5.7 -Dlucene.version=10.5.2`。
3. 另起一个 `elasticsearch:9.5.7` 临时容器（关闭安全认证，只绑 127.0.0.1:19200），用
   `elasticsearch-plugin install --batch file:///tmp/ik.zip` 装上构建出的 zip，再重启容器。
4. `TESTPW=<TestContainersConfig 里的 ES 测试口令> python3 compare.py --knowledge http://localhost:8083 --es http://localhost:<映射端口> --ik http://localhost:19200 --run target/rag-eval`

脚本把 knowledge 索引里的片段原样复制到三个索引（cjk；IK `ik_max_word` 建索引、`ik_smart` 查询；IK 全用 `ik_smart`），
发出与服务相同的 BM25 查询，再与服务返回的向量路结果做 RRF。第一行 `control` 核对重建的 cjk 结果与服务是否一致。
