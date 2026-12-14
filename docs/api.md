# API 参考

后端基于 springdoc-openapi，运行时可访问：

| 资源 | 地址 |
| --- | --- |
| Swagger UI | <http://localhost:8080/swagger-ui.html> |
| OpenAPI JSON | <http://localhost:8080/v3/api-docs> |
| 健康检查 | <http://localhost:8080/actuator/health> |

## POST /api/v1/plans

生成菜谱与购物清单。

**Request body** (`application/json`)

| 字段 | 类型 | 必填 | 默认 | 约束 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `days` | integer | 是 | 3 | 1–14 | 规划天数 |
| `avoidSpicy` | boolean | 是 | true | — | 是否忌口辣味 |
| `budget` | number | 是 | 100 | ≥10 | 食材采购总预算（元） |
| `mealsPerDay` | integer | 否 | 3 | 1–5 | 每天菜品数 |
| `servings` | integer | 否 | 2 | 1–10 | 用餐人数 |
| `preferences` | string[] | 否 | `[]` | — | 口味偏好，如 `["清淡"]` |
| `excludedIngredients` | string[] | 否 | `[]` | — | 忌口食材；含该食材的菜不会入选 |
| `staplePreference` | string | 否 | `ANY` | `ANY`/`RICE`/`NOODLES` | 主食偏好；`RICE` 排除面食类主食，`NOODLES` 反之 |
| `budgetBasis` | string | 否 | `exact` | exact / pack | 按用量或整包预算选菜 |
| `pantry` | string[] | 否 | `[]` | 最多 200 项 | 按目录名精确匹配，视为库存充足，免于采购 |

**Example**

```bash
curl -X POST http://localhost:8080/api/v1/plans \
  -H 'Content-Type: application/json' \
  -d '{
    "days": 3,
    "avoidSpicy": true,
    "budget": 100,
    "mealsPerDay": 3,
    "servings": 2,
    "preferences": ["清淡"],
    "excludedIngredients": [],
    "budgetBasis": "exact",
    "pantry": [],
    "staplePreference": "ANY"
  }'
```

**200 Response**

```json
{
  "plan": {
    "days": [
      {
        "day": 1,
        "label": "第 1 天",
        "meals": [
          {
            "name": "清炒西兰花",
            "description": "低卡高纤维，清爽解腻",
            "cookingMinutes": 12,
            "servings": 2,
            "category": "side",
            "spicyLevel": "none",
            "ingredients": [
              { "name": "西兰花", "quantity": 250, "unit": "g", "estimatedCostPerUnit": null }
            ],
            "steps": ["西兰花掰小朵焯水", "热油爆香蒜片"]
          }
        ],
        "estimatedCost": 3.96
      }
    ],
    "estimatedTotalCost": 93.57,
    "estimatedShoppingCost": 93.57,
    "summary": "3 天共 9 道菜，全部清淡不辣",
    "tips": [
      "蔬菜建议当天买当天吃，减少浪费",
      "本次采购：按实际用量约需 ¥93.57，按超市整包购买约需 ¥221.00。"
    ],
    "toolCallsUsed": ["lookupIngredientPrices"]
  },
  "shoppingList": [
    {
      "name": "西兰花",
      "quantity": 250.0,
      "unit": "g",
      "estimatedCost": 3.4,
      "category": "蔬菜",
      "usedIn": ["清炒西兰花"],
      "priceSource": "项目示例价",
      "priceDate": null,
      "priceKnown": true,
      "packCost": 6.8
    }
  ],
  "toolCalls": [
    {
      "tool": "lookupIngredientPrices",
      "arguments": "{\"names\": [\"西兰花\", \"大蒜\"]}",
      "result": "[{\"found\":true,\"name\":\"西兰花\",\"unit\":\"500g\",\"unitPrice\":6.8,...}]"
    }
  ],
  "requestEcho": {
    "days": 3,
    "avoidSpicy": true,
    "budget": 100,
    "mealsPerDay": 3,
    "servings": 2,
    "preferences": ["清淡"],
    "excludedIngredients": [],
    "budgetBasis": "exact",
    "pantry": [],
    "staplePreference": "ANY"
  },
  "shoppingPackCost": 221.00,
  "priceSummary": {
    "officialCount": 0,
    "sampleCount": 26,
    "unknownCount": 0,
    "latestOfficialDate": null
  },
  "costSummary": {
    "knownCost": 93.57,
    "knownPackCost": 221.00,
    "unknownCount": 0,
    "complete": true,
    "basis": "exact"
  }
}
```

!!! note "`summary` 里为什么没有金额"
    模型看不到合并后的购物清单，它写的金额都是猜的。后端把 `summary` / `tips` 里的金额剥掉，
    金额只从 `estimatedShoppingCost`、`shoppingPackCost`、`requestEcho.budget` 三个结构化字段渲染。
    `tips` 的最后一条由后端补上，是唯一可信的金额文案。

!!! note "`shoppingPackCost` 的作用"
    `plan.estimatedShoppingCost` 是**按实际用量**折算的精确成本；`shoppingPackCost` 是**按整包购买**的成本
    （超市只卖整袋整瓶，这个数才是真正要掏的钱）。两个数都由后端算出。

!!! note "`priceSource` / `priceSummary` 的作用"
    购物清单每一项都标明价格来自 `官方批发价` 还是 `项目示例价`，`priceDate` 是官方价发布日期。
    `priceSummary` 汇总两者条数，前端页脚据此如实说明价格出处，不会声称全部来自官方数据。
    `shoppingList[].priceKnown` 标记是否有可用于估算的价格；`unknownCount` 统计缺价项。缺价项的金额不会计入成本合计，预算结论因此不完整。

!!! note "`costSummary`：金额的口径和完整性"
    `knownCost` 是有价格的条目按实际用量的合计，`knownPackCost` 是按整包的合计。
    `complete=false` 时说明有 `unknownCount` 项缺价，合计只覆盖已知部分，不能当成完整预算。
    `basis` 记录预算比较用的口径，选菜默认按用量（exact）。页面可切换整包预算占用，已购、待购和导出金额随之切换，菜品保持不变。
    每行的 packCost 为整包估价。同名食材按单位族分行；暂无报价或单位不匹配时，priceKnown 为 false，两个金额字段均以 0 占位。

!!! note "`toolCalls` 的作用"
    这个字段记录了模型实际发起过的函数调用，是验证 Function Calling 是否生效的直接证据。
    `result` 字段截断到 200 字符，仅用于展示。

**错误响应**

```json
{
  "status": 400,
  "error": "Bad Request",
  "message": "请求参数校验失败",
  "path": "/api/v1/plans",
  "fieldErrors": { "days": "must be less than or equal to 14" }
}
```

## POST /api/v1/plans/swap

传入原计划的 `requestEcho` 作为 `request`，按天展开菜名数组，`index` 从 0 起算。示例替换第一道菜。

```json
{
  "request": {"days": 1, "mealsPerDay": 2, "servings": 2, "avoidSpicy": true, "budget": 60, "budgetBasis": "pack", "pantry": ["盐"]},
  "dishes": ["南瓜小米粥", "海带蛋花汤"],
  "index": 0
}
```

返回完整 PlanResponse，toolCalls 为空。换菜按原选菜口径比较合并后的采购成本，保留其余位置的菜名，做法和用量从菜谱库重建。库存只抵扣采购额，日成本包含库存。选择整包模式会优先降低整包支出，仍可能超预算。菜单长度错误、位置越界、菜名重复、违反筛选条件或没有替代菜时返回 400。

## GET /api/v1/prices/{ingredient}

查询单个食材价格。返回内容与模型调用工具时拿到的**完全一致**。

```bash
curl http://localhost:8080/api/v1/prices/鸡胸肉
```

```json
{
  "found": true,
  "name": "鸡胸肉",
  "unit": "500g",
  "unitPrice": 9.9,
  "category": "肉类",
  "alternatives": []
}
```

找不到时 `found` 为 `false`，并给出相近食材建议：

```json
{
  "found": false,
  "name": "鸡翅",
  "unit": "",
  "unitPrice": 0.0,
  "category": "未知",
  "alternatives": [
    { "found": true, "name": "鸡腿", "unit": "500g", "unitPrice": 12.5, "category": "肉类", "alternatives": [] }
  ]
}
```

## GET /api/v1/prices

批量查询。参数 `names` 可重复或用逗号分隔。

```bash
curl "http://localhost:8080/api/v1/prices?names=番茄,鸡蛋"
```

返回数组，每项结构与单查一致。

## GET /api/v1/prices/catalog

列出价格库中所有已知食材，供前端选择器使用。

```json
{
  "count": 152,
  "ingredients": ["五花肉", "冬瓜", "土豆", "大米", "…"]
}
```

## GET /api/v1/prices/status

查询官方批发价抓取的健康状态。抓取失败时价格会保留上一次的值，这个接口是唯一能区分
「价格没变」和「抓取已经坏了」的地方。

```json
{
  "lastAttemptAt": "2026-12-03T15:30:00+08:00",
  "lastSuccessAt": "2026-12-03T15:30:02+08:00",
  "lastSuccessDate": "2026-12-03",
  "parsedCount": 9,
  "updatedCount": 9,
  "missingCategories": [],
  "parseErrors": 0,
  "lastError": null,
  "healthy": true
}
```

`missingCategories` 列出日报里预期出现却没解析到的品类；`parseErrors` 是看起来像价格行、
但数字读不出来的条数——两者一起能区分「今天没数据」和「页面结构变了」。

## Actuator

| 端点 | 说明 |
| --- | --- |
| `/actuator/health` | 健康状态，容器 healthcheck 使用 |
| `/actuator/info` | 应用信息 |
| `/actuator/metrics` | 指标 |

## 完整 OpenAPI 规范

静态文件见 [`docs/openapi.json`](openapi.json)，
由 `docs/export_openapi.py` 从运行中的后端导出，或在 CI 中自动生成。
