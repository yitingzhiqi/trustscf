# 四方对账：数据模型、匹配口径、哈希规则与裁定（T107）

决策背景见 ADR-0013。实现：`services/reconcile-api`（模型与哈希规则）、`services/reconcile`（服务）、`tools/recon-datagen`（合成数据）。

## 1. 数据模型

四类凭据统一为一个模型 `ReconDocument`，属于一个**批次**（一批冷链水果，批次号与 IoT 批次可以相同）。

| 类型 | 典型来源方 | 必填字段 | 必须为空 |
|---|---|---|---|
| `ORDER` 订单 | `BUYER` 买方 | `orderNo`（= 单号）、`quantity`、`amount`、`currency` | `invoiceNo` |
| `RECEIPT` 收货 | `LOGISTICS` 物流（或买方） | `orderNo`、`quantity` | `amount`、`currency`、`invoiceNo` |
| `INVOICE` 发票 | `SELLER` 卖方 | `orderNo`、`quantity`、`amount`、`currency` | `invoiceNo` |
| `PAYMENT` 付款 | `FINANCIER` 金融机构（或买方） | `invoiceNo`、`amount`、`currency` | `orderNo`、`quantity` |

- 公共字段：`batchNo`、`docType`、`docNo`、`sourceParty`（`BUYER`/`SELLER`/`LOGISTICS`/`FINANCIER`）、可选 `issuedOn`（日期）。
- 标识（批次号、单号、订单号、发票号）只用 `[A-Za-z0-9][A-Za-z0-9._-]*`，最长 40；不含冒号，保证业务键无歧义；不放人名、地址等个人信息。
- 数量为正整数（箱）；金额为正、最多两位小数、不超过 `DECIMAL(18,2)`；币种为三位大写字母（ISO 4217）。
- 每份凭据的每个**版本**存一行（`recon_document`），按 `(批次, 类型, 单号, 哈希)` 唯一。

## 2. 关联规则

- **订单号关联收货与发票**：`RECEIPT.orderNo`、`INVOICE.orderNo` 指向 `ORDER.docNo`。
- **发票号关联付款**：`PAYMENT.invoiceNo` 指向 `INVOICE.docNo`。
- 一个订单可以有多张收货单（分批到货，数量相加）；一个订单只应有一张发票；一张发票可以分多笔付款（金额相加）。

## 3. 比对口径与差异类型

数量逐个整数精确比较；金额按数值比较（`1000.5` 与 `1000.50` 相等），**只在同一币种内比较**。差值一律为“实际 − 应有”。

| 差异类型 | 判定 | 数量差 | 金额差 |
|---|---|---|---|
| `MISSING_RECEIPT` | 订单没有收货单 | — | — |
| `MISSING_INVOICE` | 订单没有发票 | — | — |
| `MISSING_PAYMENT` | 发票没有付款 | — | — |
| `RECEIPT_QUANTITY_MISMATCH` | 收货数量之和 ≠ 订单数量 | 收货和 − 订单 | — |
| `INVOICE_QUANTITY_MISMATCH` | 发票数量 ≠ 订单数量 | 发票 − 订单 | — |
| `INVOICE_AMOUNT_MISMATCH` | 发票金额 ≠ 订单金额 | — | 发票 − 订单 |
| `PAYMENT_AMOUNT_MISMATCH` | 付款金额之和 ≠ 发票金额（单笔，或多笔但少付） | — | 付款和 − 发票 |
| `DUPLICATE_INVOICE` | 一个订单有多张发票（不再逐张比对数量金额） | 发票数量和 − 订单 | 发票金额和 − 订单 |
| `DUPLICATE_PAYMENT` | 一张发票有多笔付款且合计多付 | — | 付款和 − 发票 |
| `CURRENCY_MISMATCH` | 关联凭据币种不同（只跳过金额比较，数量照常比较） | — | — |
| `CONFLICTING_VERSIONS` | 同一单号出现多个不同内容的版本 | — | — |
| `ORPHAN_DOCUMENT` | 收货/发票指向不存在的订单，或付款指向不存在的发票 | — | — |

- 有争议（`CONFLICTING_VERSIONS`）的单号不参与其他比对：在裁定出哪个版本是真的之前，拿任何一个版本去比都是猜。争议订单所在链条（收货、发票及其付款）不再报其他差异；争议收货、发票、付款分别跳过对应检查，也不算孤儿。
- 每条差异列出涉及的全部凭据及其来源方。输出顺序固定：先争议，再按订单号逐单（收货、发票），再按发票号（付款），最后孤儿；同样的输入永远得到同样的清单。

## 4. 哈希规则（存证与裁定共用，不得修改）

```
hash = SHA-256( UTF-8( canonicalJson(document) ) )
businessKey = "recon:" + batchNo + ":" + docType + ":" + docNo
```

规范化 JSON：

1. 对象只含 `amount, batchNo, currency, docNo, docType, invoiceNo, issuedOn, orderNo, quantity, sourceParty` 中**有值**的字段，空字段不写（不写成 `null`）。
2. 键按字典序（Unicode 码点）排列，即上面的顺序。
3. 除字符串内部外没有任何空白。
4. `amount` 写成**两位小数的字符串**（`"12000.50"`）；`quantity` 写成 JSON 整数；`issuedOn` 写成 ISO 日期字符串（`"2026-12-09"`）；枚举写名字（`"INVOICE"`、`"SELLER"`）。
5. 标识只含 ASCII 字母数字与 `._-`，所以字符串不需要转义。

示例（单测 `DocumentHashingTest` 的金样例，SHA-256 由 Python 独立算出）：

```
{"amount":"12000.50","batchNo":"B20261209","currency":"CNY","docNo":"INV-0001","docType":"INVOICE","issuedOn":"2026-12-09","orderNo":"PO-0001","quantity":120,"sourceParty":"SELLER"}
→ e3b2484d24cc9b3402861f33b76c2772050f0dfc83473a267af3aec2619ea001
```

Python 复现：`hashlib.sha256(json.dumps(obj, sort_keys=True, separators=(",", ":")).encode()).hexdigest()`（`obj` 里金额已是两位小数字符串）。

## 5. 事前存证与裁定

1. 来源方生成原件后、任何差异或篡改发生之前，对每份原件调用 ledger `POST /api/ledger/anchors`（`anchorHash`）。合成数据脚本按这个顺序执行，单测 `DatagenTest` 校验“全部存证在任何提交之前”。
2. 裁定（`GET /api/reconcile/discrepancies/{id}/arbitration` 或 `GET /api/reconcile/batches/{批次}/documents/{类型}/{单号}/arbitration`）对涉及的每份凭据：从库里的字段**重算**哈希，调用 ledger `verifyHash`（`GET /api/ledger/anchors/{key}/verification?hash=`）。

| 每份结果 | 含义 |
|---|---|
| `MATCH` | 与来源方当初存证的一致 |
| `MISMATCH` | 存证后被改过（`onChainHash` 是原件哈希） |
| `NOT_ANCHORED` | 从未存证 |

| 结论 | 条件 |
|---|---|
| `TAMPERED` | 至少一份 `MISMATCH`：那几份是被改过的记录 |
| `UNDECIDABLE`（无法裁定） | 没有 `MISMATCH`，但至少一份 `NOT_ANCHORED` |
| `AUTHENTIC` | 全部 `MATCH`：差异是真实业务差异，没人篡改 |

## 6. 幂等

- 提交凭据：自然键 `(批次, 类型, 单号, 哈希)`；重复提交返回原行，`created: false`。
- 对账运行：`(批次, 输入指纹)` 唯一；输入不变时返回同一次结果（200，`replayed: true`），并发运行由唯一索引保证只落一行。
- 裁定：只读，不落库。
