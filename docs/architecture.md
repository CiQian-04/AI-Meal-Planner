# 架构设计

## 模块划分

```mermaid
flowchart TB
    subgraph 前端
        A[App.vue] --> B[PlanForm.vue]
        A --> C[RecipeCard.vue]
        A --> D[ShoppingList.vue]
        A --> E[api/client.ts]
    end

    subgraph 后端
        F[MealPlanController]
        G[MealPlanService]
        H[ChatClientConfig]
        I[ToolCallRecordingAdvisor]
        J[ShoppingListService]
        K[IngredientPriceTools]
        L[IngredientPriceService]
    end

    E --> F
    F --> G
    G --> H
    H --> M[大模型]
    M -.tool_calls.-> I
    I -.执行.-> K
    G --> J
    J --> L
    L --> K
```

## 三、模型自己调用价格函数 {#function-calling}

这是后端最核心的部分。

### 1. 用 `@Tool` 声明函数

`backend/src/main/java/com/mealplanner/tool/IngredientPriceTools.java`

```java
@Tool(name = "lookupIngredientPrices",
      description = """
              批量查询多个食材的单价（单位：人民币元），用于一次性为一道菜或一天的菜单估算成本。
              参数 names 是中文食材名数组。返回数组，每项含 name、unit、unitPrice、category、found。""")
public String lookupIngredientPrices(
        @ToolParam(description = "食材名称数组，使用中文，例如 [\"鸡胸肉\", \"番茄\"]", required = true)
        List<String> names) {
    // ...
}
```

`@Tool` 的 `description` 就是给模型看的说明书——**写清楚工具的用途和参数格式，模型才会用对**。

### 2. 注册成 ToolCallbackProvider

```java
@Bean
public ToolCallbackProvider ingredientToolProvider(IngredientPriceTools priceTools) {
    return MethodToolCallbackProvider.builder().toolObjects(priceTools).build();
}
```

Spring AI 会把这个对象里所有 `@Tool` 方法的 JSON Schema 发给模型。

### 3. 挂上 ToolCallAdvisor

```java
@Bean
public ChatClient chatClient(ChatModel chatModel, ToolCallbackProvider ingredientToolProvider,
        ToolCallingManager toolCallingManager) {
    return ChatClient.builder(chatModel)
            .defaultToolCallbacks(ingredientToolProvider)
            .defaultAdvisors(
                    ToolCallRecordingAdvisorHolder.ADVISOR,
                    ToolCallAdvisor.builder().toolCallingManager(toolCallingManager).build())
            .build();
}
```

!!! warning "容易踩的坑"
    `ToolCallAdvisor` 是执行函数调用循环的 advisor。**只注册工具不注册它，工具会被告知给模型但永远不会执行。**
    另外 `defaultToolCallbacks` 和请求级 `.tools(...)` 不要同时用同名工具，
    Spring AI 会直接抛 `Multiple tools with the same name`。

### 4. 结构化输出

```java
CallResponseSpec spec = chatClient.prompt()
        .system(systemPrompt(request))
        .user(userPrompt(request))
        .call();

MealPlan plan = spec.entity(MealPlan.class);
```

`entity(Class)` 内部用 `BeanOutputConverter`，会根据 `MealPlan` 的 record 定义生成 JSON Schema，
并在模型输出后强制反序列化成对象。

## 四、如何拿到函数调用轨迹

这是个容易踩的坑：**最终返回的 `ChatResponse` 只包含最后一轮对话**，中间的 tool call 已经不在里面了。

原因在 `ToolCallAdvisor` 内部：

```java
chatClientResponse = callAdvisorChain.copy(this).nextCall(processedChatClientRequest);
```

`copy(this)` 会**只保留自己之后的 advisor**并重建链，然后循环调用模型直到没有 tool calls。

所以要拿到每一轮的 tool calls，需要一个排在 `ToolCallAdvisor` **之后**的 advisor：

```java
public class ToolCallRecordingAdvisor implements CallAdvisor, BaseAdvisor {

    @Override
    public int getOrder() {
        // ToolCallAdvisor 的默认 order 是 HIGHEST_PRECEDENCE + 300
        return BaseAdvisor.HIGHEST_PRECEDENCE + 301;
    }

    @Override
    public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
        record(response);   // 每一轮都会经过这里
        return response;
    }
}
```

两个关键点：

1. **order 必须在 `ToolCallAdvisor` 之后**，否则重建链时会把它排除掉，永远看不到中间的 tool calls。
2. **不要覆盖 `adviseCall()`**。`BaseAdvisor` 的默认实现会在链的两端调用 `before()`/`after()`；
   一旦自己覆盖 `adviseCall()` 直接 `chain.nextCall()`，`after()` 就再也不会被调用。

### 工具的返回值不在请求它的那一轮里

上面记下来的只有**模型请求了什么**，没有**工具返回了什么**——因为工具输出不会回到
发请求的那一轮响应上。

工具执行完后，输出会作为一条 `role=tool` 消息追加进对话，跟**下一次**请求一起发给模型。
所以要拿到结果，得在 advisor 的 `before()` 里把上一轮的工具输出取出来，回填到对应的调用记录上：

```java
@Override
public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
    for (var message : request.prompt().getInstructions()) {
        if (message instanceof ToolResponseMessage toolMessage) {
            for (var response : toolMessage.getResponses()) {
                attach(response.responseData());   // 回填到最早一条还没结果的记录
            }
        }
    }
    return request;
}
```

`ToolResponseMessage.getResponses()` 返回的 `ToolResponse` 有三个字段：
`id`（工具调用 id）、`name`（函数名）、`responseData`（返回值 JSON）。

前端界面上「查看返回结果」折叠面板展示的就是这个 `responseData`。

## 五、购物清单合并 {#shopping-list}

模型给出的菜谱里，同一种食材会出现在多道菜中。`ShoppingListService` 负责合并：

```java
Map<String, Accumulator> merged = new LinkedHashMap<>();
for (var day : plan.days()) {
    for (Recipe recipe : day.meals()) {
        for (Ingredient ingredient : recipe.ingredients()) {
            String key = ingredient.name().trim().toLowerCase(Locale.ROOT);
            Accumulator acc = merged.computeIfAbsent(key,
                    k -> new Accumulator(ingredient.name(), ingredient.unit()));
            acc.quantity += ingredient.quantity();
            acc.usedIn.add(recipe.name());
        }
    }
}
```

合并后重新按价格库计价，保证 **UI 显示的金额 = 模型规划时看到的单价**。

### 金额以谁为准

合并后的总额和模型自己写的总额会有**分位差异**：模型是逐条食材四舍五入再相加，
后端是先累加未舍入的值再四舍五入。3 天 9 道菜的量级下，差 1 分钱是常态。

如果把两个数字都发给用户，界面上会出现「概览写 ¥59.15、清单合计 ¥59.14」这种矛盾。
所以后端的做法是：

- `shoppingList[].estimatedCost` 和 `plan.estimatedShoppingCost` —— **后端算的**，权威值；
- `plan.summary` 里模型写的金额 —— 若与权威值不符，**替换成权威值**再返回。

```java
static String reconcile(String summary, double modelCost, double actualCost) {
    if (Math.abs(modelCost - actualCost) < 0.005) {
        return summary;   // 容差内，保持原文
    }
    return summary.replace(String.format("%.2f", modelCost),
                           String.format("%.2f", actualCost));
}
```

用户读到的两处金额永远一致，代价是模型的文案偶尔会被动一下——这比数字打架好。

## 菜谱库：菜由后端选，用量由后端定 {#recipe-library}

模型曾经可以自由编菜，代价是同一周的菜单里反复出现同样的菜，而且它写的用量并不可靠。
现在菜品来自一份**人工编写的菜谱库**（`backend/src/main/resources/data/recipes.json`），
分工重新划定：

| 谁来决定 | 什么 |
| --- | --- |
| `MenuPlanner`（后端） | 选哪些菜：过滤忌口/辣味/主食偏好，再按预算挑 |
| `RecipeLibrary`（后端） | 每道菜用什么、用多少：人工编写的绝对用量 |
| `RecipeBinder`（后端） | 校正：模型自创的菜、重复的菜一律换成库里的菜，用量以库为准 |
| 模型 | 怎么写：描述、步骤、summary、tips，以及把菜安排到哪一天 |

数据流：

```
PlanRequest
   ↓
RecipeLibrary.eligible()      过滤忌口 / 辣味 / 主食偏好
   ↓
MenuPlanner.select()           按预算选菜（不足时缩小份量）
   ↓
模型                          按给定菜品写 JSON（用量照抄）
   ↓
RecipeBinder.bind()            替换越界与重复的菜，用量以库为准
   ↓
ShoppingListService            合并、计价
```

### 为什么选菜也要在后端 {#budget-aware-selection}

菜谱库里的菜不便宜：中位单价约 ¥7.8，均值 ¥15，9 道菜按均值算就是 ¥135，
已经超过 ¥100 的预算。模型以前可以自己挑便宜的菜，菜谱库把这个自由度拿掉了，
预算就只能由**知道价格的一方**来守。

`MenuPlanner` 的做法：

1. 单道菜的成本超过「一天预算」的先排除；
2. 在剩下的菜里**均匀取样**，而不是从头取最便宜的——否则菜单会塌缩成一堆便宜素菜；
3. 还超预算就把最贵的一道换成没上桌的更便宜的一道，反复进行；
4. 仍然超预算就按比例缩小份量（最低到 50%）。

实测（3 天 × 3 道）：

| 预算 | 选出的成本 | 菜单 |
| --- | --- | --- |
| ¥60 | ¥54.90 | 全是便宜菜 |
| ¥100 | ¥93.57 | 南瓜小米粥 / 青椒肉丝 / 可乐鸡翅 / 蒜蓉粉丝蒸虾 … |
| ¥200 | ¥128.47 | 加上西红柿炖牛腩、莲藕排骨汤 |

### 用量不再由模型决定 {#library-is-authoritative}

库里的用量是人工编写的绝对值（`西兰花 250g`、`鸡蛋 3 个`），模型只需照抄。
后端在 `RecipeBinder` 里再次用库里的值覆盖模型的输出，所以：

- 模型写 `1.25 g` 也不会污染采购清单——`QuantityNormalizer` 从此退居为兜底；
- 同一道菜在一周里出现两次会被换成库里的另一道菜；
- 模型编出来的菜名会被换成库里的菜。

`scripts/verify.sh` 有一条断言守着这件事：**返回的每一道菜的用量必须与菜谱库逐字一致**。

## 数据模型 {#data-model}

```
MealPlan
├── days: List<DayPlan>
│   └── DayPlan
│       ├── day: int
│       ├── label: String
│       ├── meals: List<Recipe>
│       │   └── Recipe
│       │       ├── name, description, category, spicyLevel
│       │       ├── cookingMinutes, servings
│       │       ├── ingredients: List<Ingredient>
│       │       └── steps: List<String>
│       └── estimatedCost: double
├── estimatedTotalCost: double
├── estimatedShoppingCost: double
├── summary: String
├── tips: List<String>
└── toolCallsUsed: List<String>
```

全部使用 Java `record`，Jackson 与 `BeanOutputConverter` 都能直接处理。

## 价格计算规则

价格库里的每条记录带**计价单位**（如 `500g`、`10个`），换算时统一折算到基准单位：

| 输入单位 | 基准单位 | 系数 |
| --- | --- | --- |
| `kg` / `千克` / `公斤` | g | ×1000 |
| `g` / `克` | g | ×1 |
| `l` / `升` | ml | ×1000 |
| `ml` / `毫升` | ml | ×1 |
| 其他（`个`、`把`…） | 个 | ×1 |

单位解析集中在 `com.mealplanner.unit.UnitConverter`，`IngredientPriceTools` 和
`IngredientPriceService` 共用同一套换算，工具返回值与购物清单金额不会漂移。

### 官方批发价与超市包装价 {#official-vs-pack}

农业农村部的每日批发价日报只报「元/公斤」，而价格库是按超市包装计价的（`500g`、`10个`）。
两者的单位族不一定一致，所以同步时按包装类型分别处理：

- **按重量计价的包装**（`牛肉 500g`）：可以直接换算，官方价替换包装价，来源标记为官方；
- **按个数或体积计价的包装**（`鸡蛋 10个`、`生抽 500ml`）：官方价无法在不做假设的前提下折算成
  该包装，**因此保留原包装与原价格**，官方价单独记在 `officialPricePerKg` 里作为参考。

第二条是硬要求。把 `鸡蛋 10个` 换成 `500g` 会让单位族从计数变成重量，模型写的「鸡蛋 3 个」
与包装再也无法比较，`costFromPrice` 返回 0 —— 鸡蛋变成免费。这与采购金额算成 `¥4.36`
是同一类根因：**单位族对不上时，代价会静默地变成 0，而不是报错。**

响应的 `priceSummary` 会统计官方价与示例价各占多少行，前端据此如实说明价格出处。

### 模型的三种计量写法 {#unit-normalization}

模型并不总是按同一套约定写用量，同一轮对话里甚至会混着来：

| 写法 | 例子 | 含义 |
| --- | --- | --- |
| 绝对用量 | `300 g` | 300 克，本来就对 |
| 回显包装规格 | `1.0 × "500g"` | 一包 500 克（工具刚返回的 `unit` 被它抄了过去） |
| 千克数值配克单位 | `1.25 g` | 1.25 千克 |

后两种如果直接拿去算钱，结果会差 100 到 500 倍——10 天 30 道菜算出来只有 ¥4.36 就是这么来的。
`QuantityNormalizer` 在合并和定价之前把每一行折算成**绝对用量 + 基准单位**：

1. 包装规格按「几份」理解，`1.0 × "500g"` → 500 g；只有当这个读法明显离谱（比如 300 份）时才退回绝对读法。
2. 千克数值用价格库的包装规格当尺子判断：原值相对一包小得离谱（主料 < 5%、调料 < 0.2%），
   且放大 1000 倍后落回合理区间，才判定是单位写错。
3. 判定需要佐证：同一道菜里有两处以上可疑就整体放大；只有一处时，主料可以直接判定，
   调料则要求小到 50 毫克以下（那一定不是人写的用量）。

同一份菜谱换成三种写法，后端算出来的采购成本必须一致——这条断言写进了 `scripts/verify.sh`，
CI 每次都会跑。

```java
double base = UnitConverter.toBaseUnits(quantity, unit);   // "500g" × 1.0 -> 500
double packSize = UnitConverter.parse(price.unit()).baseSize();
double cost = base / packSize * price.unitPrice();        // 500/500 * 28.00 = 28.00
```

单位族对不上时（比如按 500g 计价却用「个」来买）宁可报 0，也不给一个看着合理但错的数。

### 两个金额口径 {#two-costs}

- `plan.estimatedShoppingCost`：**按实际用量**折算的精确成本，也就是清单上每行 `estimatedCost` 的合计；
- `shoppingPackCost`：**按整包购买**的成本，超市只卖整袋整瓶，这个数才是真正要掏的钱。

两个数都会给到前端，tips 末尾也会由后端补一条权威说明：

> 本次采购：按实际用量约需 ¥148.62，按超市整包购买约需 ¥277.50。

模型自己写的金额一律以这两个后端算出来的数为准（`rewriteCostFigures`），
但**预算数字不动**——模型复述预算没问题，自造一个成本才有问题。

## 前端设计

纯展示型 UI，不需要 Pinia 之类的状态管理：

- `App.vue` 持有唯一的 `response` 状态，`computed` 派生预算占用率、总价等派生数据。
- `ShoppingList.vue` 接收 `checked: Set<string>`，勾选状态由父组件持有，勾选时整体替换 Set 触发更新。
- 导出走 `Blob` + `URL.createObjectURL`，无需后端接口。

```
frontend/src/
├── App.vue                    # 页面编排、请求、导出
├── components/
│   ├── PlanForm.vue           # 输入表单
│   ├── RecipeCard.vue         # 单道菜的卡片
│   └── ShoppingList.vue       # 可勾选清单
├── api/client.ts              # fetch 封装
├── types.ts                   # 与后端 DTO 对应的类型
└── assets/main.css            # 全部样式
```

## 错误处理

`GlobalExceptionHandler` 统一处理：

| 异常 | 状态码 | 响应 |
| --- | --- | --- |
| `MethodArgumentNotValidException` | 400 | 字段级校验错误 |
| `HttpMessageNotReadableException` | 400 | 请求体格式错误 |
| 其他异常 | 500 | 异常信息 + 请求路径 |
