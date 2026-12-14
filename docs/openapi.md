# OpenAPI 规范

本服务的完整接口描述由 springdoc-openapi 在运行时生成。

| 资源 | 地址 |
| --- | --- |
| 运行时 JSON | <http://localhost:8080/v3/api-docs> |
| 交互式 UI | <http://localhost:8080/swagger-ui.html> |
| 仓库内导出文件 | [openapi.json](openapi.json) |

仓库内的 `openapi.json` 是导出快照。**改了请求或响应模型后必须重新导出并提交**，
文档站不会自动重生成它。`scripts/verify.sh` 会用运行时契约和它对比，过期会直接失败；
Docs Pages 工作流在发布前也会执行导出。需要后端正在运行：

```bash
python docs/export_openapi.py
```

字段级说明、请求示例和响应示例见 [API 参考](api.md)。

## 接口一览

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/v1/plans` | 生成菜谱与购物清单，可传 budgetBasis 和 pantry |
| `POST` | `/api/v1/plans/swap` | 按原条件替换指定位置的菜品并重算 |
| `GET` | `/api/v1/prices` | 批量查询食材价格 |
| `GET` | `/api/v1/prices/{ingredient}` | 查询单个食材价格 |
| `GET` | `/api/v1/prices/catalog` | 列出所有已知食材 |
| `GET` | `/api/v1/prices/status` | 官方批发价抓取状态与健康度 |

价格接口返回的 `unit` / `unitPrice` 与模型 Function Calling 看到的是同一份数据，
可以直接拿来对账。

## 数据结构的几个约定

- **用量**：`quantity` 是绝对用量，`unit` 只会是 `g`、`ml` 或归一化后的计数单位「个」。
  计数单位（`枚`/`根`/`片` 等）会被归一化成「个」，成本换算不受影响。
- **金额**：`plan.estimatedShoppingCost`（按实际用量）、`shoppingPackCost`（按整包购买）、
  `requestEcho.budget`（用户预算）是三个权威金额。`summary` 和 `tips` 里不会出现金额，
  唯一例外是 `tips` 最后一条由后端补上的成本说明。
- **价格来源**：购物清单每一项都有 `priceSource`（`官方批发价` 或 `项目示例价`）和
  `priceDate`；`priceKnown` 标记是否有可用价格，`priceSummary.unknownCount` 统计缺价项。
- **成本口径与完整性**：`costSummary.knownCost` 是按实际用量的已知成本，`knownPackCost` 是按整包；
  `complete=false` 表示有缺价项，合计只覆盖已知部分，不能当成完整预算。`basis` 记录比较口径。

每行 `packCost` 为整包估价。同名食材按单位族分行，无法换算时标为“单位不匹配”，没有报价时标为“暂无报价”。两者均计入缺价行数。

## 错误响应

| 状态码 | 场景 |
| --- | --- |
| `400` | 参数校验失败（天数超范围、预算为负、JSON 格式错误） |
| `500` | 模型调用失败或返回内容无法解析为 `MealPlan` |

错误体统一为：

```json
{
  "status": 400,
  "error": "Bad Request",
  "message": "请求参数校验失败",
  "path": "/api/v1/plans",
  "fieldErrors": { "days": "must be less than or equal to 14" }
}
```
