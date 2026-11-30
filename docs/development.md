# 开发指南

## 项目结构

```
meal-planner/
├── backend/                 Spring AI 后端
│   ├── pom.xml
│   ├── Dockerfile
│   └── src/main/java/com/mealplanner/
│       ├── config/           ChatClient、OpenAPI、CORS 配置
│       ├── controller/       REST 接口
│       ├── exception/        统一异常处理
│       ├── model/            领域模型（record）
│       ├── service/          业务逻辑
│       └── tool/             @Tool 函数与调用轨迹记录
├── frontend/                Vue 3 前端
│   ├── package.json
│   ├── Dockerfile
│   ├── nginx.conf
│   └── src/
├── docs/                    MkDocs 文档站点
├── tools/                   离线 mock 模型服务
├── scripts/                 本地运行与验证脚本
├── .devcontainer/           Dev Container 配置
├── .github/workflows/       CI、发版、安全扫描
├── docker-compose.yml
└── release-please-config.json
```

## 后端

### 构建与测试

```bash
cd backend
mvn -B -ntp verify        # 编译 + 测试
mvn spring-boot:run       # 本地启动
```

### 添加新的食材价格 {#ingredient-prices}

未被官方日报覆盖的食材仍使用 `IngredientPriceTools` 静态初始化块中的项目示例价。应用启动时及每日北京时间 15:30 会读取农业农村部市场与信息化司公开的批发价格日报，更新日报中明确公布的单品价格。抓取失败时保留已有价格；公开日报没有给出单个蔬菜/水果报价时，不会用大类均价或涨跌幅伪造单品价格。

**日报只报「元/公斤」，但价格库按超市包装计价，两者的单位族不一定一致。** 所以同步时按单位族判断：

| 现有包装 | 处理方式 | 例子 |
| --- | --- | --- |
| 按重量计价 | 直接换算成该包装的价格，来源标记为官方 | `牛肉 500g` ← 60 元/公斤 → 30 元/500g |
| 按个数/体积计价 | **保留原包装与原价格**，官方价单独记为参考价 | `鸡蛋 10个` 8.50 元不变，官方参考价 11.10 元/公斤 |

第二条是必须的：若把 `鸡蛋 10个` 改成 `500g`，单位族就从计数变成重量，模型写的「鸡蛋 3 个」再也算不出钱——单位族不匹配时代价函数返回 0，鸡蛋白吃。这与「采购金额算成 ¥4.36」是同一类 bug。

前端会如实显示价格出处（购物清单每项带来源标签，页脚显示「N 项官方价 / M 项示例价」），不要无条件声称全部来自官方数据。

每日同步可通过 `mealplanner.prices.moa-sync.enabled=false` 关闭。数据来源：<https://scs.moa.gov.cn/jcyj/>。

**同步结果会落盘。** 官方价写在 `data/price-snapshot.json`（相对进程工作目录），
应用启动时先恢复这份快照再去同步，所以重启后官方价不会退回示例价。
删掉这个文件即可回到内置示例价。路径可用 `PRICE_SNAPSHOT_PATH` 环境变量覆盖，
设为空字符串则关闭持久化。Docker Compose 把该目录挂到了 `price-data` 卷上，
容器重建也会保留。

快照只保存官方价相关条目（9 条左右），示例价仍然来自 `data/prices.json` 源文件。

示例价维护位置：`backend/src/main/resources/data/prices.json`，一个食材一条：

```json
"鸡胸肉": { "unit": "500g", "unitPrice": 9.90, "category": "肉禽" }
```

三个字段分别是：计价单位（如 `500g`、`10个`）、单价（元）、购物分类。

离线 mock 服务读的是同一个文件，所以改完价格两边一起变，不会出现「线上一个价、测试另一个价」。

### 添加新的菜品 {#add-a-dish}

菜谱库在 `backend/src/main/resources/data/recipes.json`，加菜只要往 `recipes` 数组里加一条：

```json
{
  "name": "清炒西兰花",
  "description": "低卡高纤维，清爽解腻",
  "category": "side",
  "staple": "NONE",
  "spicyLevel": "none",
  "cookingMinutes": 12,
  "servings": 2,
  "ingredients": [
    { "name": "西兰花", "quantity": 250, "unit": "g" },
    { "name": "大蒜", "quantity": 10, "unit": "g" }
  ],
  "steps": ["西兰花掰小朵焯水", "热油爆香蒜片", "下西兰花大火翻炒"]
}
```

字段说明：

| 字段 | 取值 | 说明 |
| --- | --- | --- |
| `name` | 中文菜名 | 不能与已有菜重名 |
| `category` | `main` / `side` / `soup` | 主菜 / 配菜 / 汤 |
| `staple` | `NONE` / `RICE` / `NOODLES` | 是否带米饭类或面食类主食，决定「主食偏好」如何过滤 |
| `spicyLevel` | `none` / `mild` / `medium` / `hot` | 用户勾了「不吃辣」时只有 `none` 的菜会被选 |
| `servings` | 人数 | 用量是写给几个人吃的，后端会按人数等比放大 |
| `ingredients[].quantity` | 绝对数值 | **必须是绝对用量**，不是包装规格，也不是千克数值配克单位 |
| `ingredients[].unit` | `g` / `ml` / `个` | 只能是基础单位；`枚`、`根`、`片` 等计数单位会自动归一化成「个」 |

食材名必须与价格库 `data/prices.json` 里的名字一致，否则那道菜的食材算不出钱。
`RecipeLibraryTests` 有一条用例专门检查这件事。

改完菜谱库不用动 Java 代码；离线 mock 服务读的是同一个文件，所以测试和线上跑的是同一批菜。

### 添加新的工具函数 {#add-a-tool}

在 `IngredientPriceTools` 里加一个 `@Tool` 方法即可：

```java
@Tool(name = "checkNutrition",
      description = "查询食材的营养信息，例如蛋白质含量、热量。参数 name 使用中文食材名。")
public String checkNutrition(
        @ToolParam(description = "食材名称，使用中文", required = true) String name) {
    return toJson(Map.of("name", name, "caloriesPer100g", 120));
}
```

Spring AI 会自动把它注册进工具列表，**不需要改配置**。

方法上的 `@Tool` / `@ToolParam` 来自 `org.springframework.ai.tool.annotation`。

### 调整提示词 {#tune-the-prompt}

系统提示词在 `MealPlanService.systemPrompt()`，用户提示词在 `userPrompt()`。

提示词里的硬性要求直接对应 JSON 字段，例如：

```
- estimatedTotalCost 为各道菜成本之和；estimatedShoppingCost 为合并同类食材后的实际采购成本。
- spicyLevel 在用户要求不吃辣时必须为 "none"。
```

### 用量的单位约定 {#unit-contract}

模型写用量时有三种习惯：`300 g`（绝对用量）、`1.0 × "500g"`（回显包装规格）、
`1.25 g`（千克数值配克单位）。后两种会让采购金额差 100 到 500 倍，所以提示词里明确约定：

```
- quantity 是这道菜实际用量的绝对数值，unit 只能是基础单位：重量用 g（克），体积用 ml（毫升），计数用 个/根/枚/片/张/块。
- 严禁把 unit 写成价格工具返回的包装规格（例如 500g、10个、1L），也严禁用千克数值配克单位。
- 调料直接写克或毫升（例如 盐 3、生抽 15、食用油 20），不要写 0.003 这种千克数值。
```

提示词只能降低模型跑偏的概率，真正的兜底是后端的 `QuantityNormalizer`——
它会在合并和定价之前把每一行折算成绝对用量，详见[架构文档](architecture.md#unit-normalization)。

### 新增接口

1. 在 `model` 包写 record（请求/响应）
2. 在 `service` 包写业务逻辑
3. 在 `controller` 包写 REST 接口，用 `@Tag` / `@Operation` 补充 OpenAPI 文档
4. 在 `GlobalExceptionHandler` 里补充异常处理（如有需要）

## 前端 {#frontend}

```bash
cd frontend
npm install
npm run dev         # 开发服务器
npm run build       # 生产构建
npm run type-check  # TypeScript 类型检查
```

### 修改样式 {#styles}

所有样式集中在 `src/assets/main.css`，用 CSS 变量定义主题色：

```css
:root {
  --primary: #e8622c;
  --accent: #0f766e;
  --danger: #b42318;
}
```

### 添加组件

组件放在 `src/components/`，用 `<script setup lang="ts">` 语法：

```vue
<script setup lang="ts">
import type { Recipe } from '@/types'

defineProps<{ recipe: Recipe }>()
</script>

<template>
  <article class="recipe-card">...</article>
</template>
```

类型定义集中在 `src/types.ts`，与后端 DTO 一一对应。

## 离线验证

不需要 API Key 就能跑通完整链路：

```bash
# 后端接口验证
bash scripts/verify.sh

# 浏览器端到端验证（会截图到 C:/tmp/shots）
bash scripts/ui-verify.sh
```

`ui-verify.sh` 使用本机已安装的 Chrome 或 Edge 驱动真实浏览器，模拟填写表单、生成菜谱、
勾选购物清单、导出 TXT 的完整流程，并断言页面渲染结果。

## Dev Container

用 VS Code 打开项目时会自动进入 Dev Container：

- JDK 21 + Node 22 LTS
- 端口 8080（后端）、5173（前端）自动转发
- `scripts/dev-setup.sh` 在创建后自动预热 Maven 依赖与 npm 依赖

## 提交规范

项目使用 Release Please，采用 Conventional Commits：

| 前缀 | 用途 | 版本影响 |
| --- | --- | --- |
| `feat:` | 新功能 | 次版本 |
| `fix:` | 修复问题 | 修订号 |
| `perf:` | 性能优化 | 修订号 |
| `docs:` | 文档 | 修订号 |
| `refactor:` | 重构 | 修订号 |
| `chore:` / `ci:` / `build:` | 杂项 | 不影响 |

提交信息示例：

```bash
git commit -m "feat: 支持按人数自动换算食材用量"
git commit -m "fix: 修正克与千克换算时的除零错误"
```
