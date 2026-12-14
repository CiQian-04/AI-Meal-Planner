<div align="center">

# 🍜 AI 菜谱规划师

**输入「3 天、不吃辣、预算 100 元」，AI 自己查价、从 75 道菜谱里挑菜，生成菜谱和购物清单。**

[![Spring AI](https://img.shields.io/badge/Spring%20AI-2.1.0-6db33f)](https://docs.spring.io/spring-ai/reference/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-343b3d)](https://spring.io/projects/spring-boot)
[![Vue](https://img.shields.io/badge/Vue-3.5-42b883)](https://vuejs.org/)
[![Vite](https://img.shields.io/badge/Vite-8-646cff)](https://vite.dev/)
[![Java](https://img.shields.io/badge/Java-21-orange)](https://openjdk.org/)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

</div>

## 演示

![AI 菜谱规划师演示](docs/assets/demo.gif)

> 上面这段 GIF 是**真实浏览器录制**的：脚本驱动 Chrome 填写条件、点击生成、展开工具返回、
> 勾选购物清单、导出 TXT，每一帧都是实际运行的界面。录制脚本见 `frontend/scripts/record-demo.mjs`，
> 帧合成脚本见 `tools/build_gif.py`。

## 它和普通菜谱网站有什么不同

### 1. 价格必须查，不能编

模型**不知道**食材价格。

普通做法是让大模型直接生成菜谱，价格靠模型"编"——结果通常是"约 20 元"这种没法核对的数字。

这个项目里，模型要报价就必须**自己发起函数调用**：

```
模型：我要做宫保鸡丁，先查一下鸡胸肉和豆瓣酱多少钱
        ↓ tool_calls: lookupIngredientPrices(["鸡胸肉", "豆瓣酱"])
Java：  @Tool 方法执行，返回真实单价
        ↓
模型：鸡胸肉 500g 9.90 元……好，这道菜成本 12.4 元，在预算内
```

后端会把模型实际发起过的调用记录在响应的 `toolCalls` 字段里，可以直接验证：

```json
"toolCalls": [
  {
    "tool": "lookupIngredientPrices",
    "arguments": "{\"names\": [\"番茄\", \"鸡蛋\", \"鸡胸肉\", \"西兰花\", \"土豆\", \"猪里脊\", \"香菇\", \"食用油\"]}",
    "result": "[{\"found\":true,\"name\":\"番茄\",\"unit\":\"500g\",\"unitPrice\":4.5,\"category\":\"蔬菜\"}, ...]"
  }
]
```

### 2. 菜品来自菜谱库，不是模型现编

早期版本让模型自由发挥，结果三天菜单能重复两道菜，用量也忽多忽少。

现在 `data/recipes.json` 里放着 **75 道菜**，每道都有固定的食材、绝对用量、辣度、是否主食、
烹饪时长。后端先按忌口、辣度、主食偏好筛出可用的菜，模型只负责三件事：写描述、写步骤、
把菜排进每天的餐次。**菜名和用量以库为准**——模型写歪了，`RecipeBinder` 会把它绑回库里的菜。

### 3. 预算在选菜时就管住

菜谱固定之后，预算不能等模型挑完再算——库里有些菜本身就不便宜。

`MenuPlanner` 在调模型**之前**就把菜选好：按成本排序，取出预算能覆盖的那一段，再在这一段里
**均匀取样**，避免每次都挑最便宜的几道。预算按天封顶，留 5% 余量；实在超了就按比例减份量，
但不会低于原用量的 50%。

### 整包选菜、库存与换菜

在表单选择「按整包采购」，再选择家中已有且足够本次使用的食材。系统会合并整份菜单的用量，扣除已有食材后按包装向上取整。初选超预算时，逐道比较新增采购额，保留更省钱的组合。这种算法不保证找到全局最优解，预算不足时页面会提示差额。

点击菜谱卡片上的「换一道」，系统会在符合忌口、辣度和主食条件的未选菜品中挑选采购成本最低的替代项，并重算清单。换菜无需调用模型。勾选过的食材若用量增加，需要再次确认。最近五份计划保存在当前浏览器中。

### 4. 每个价格都能溯源

购物清单每一项都标了价格来源：`官方批发价`（农业农村部全国农产品批发价格日报）还是
`项目示例价`。官方价会在启动时从快照恢复，同步成功后原子写回 `data/price-snapshot.json`，
重启不丢。页脚会如实说明这一单里有多少项是官方价——不会把示例价说成官方数据。

## 技术亮点

### 后端：Spring AI Function Calling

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

三个模型可调用的工具：`lookupIngredientPrice`（单个）、`lookupIngredientPrices`（批量）、
`estimateDishCost`（按食材清单估一道菜）。价格库 `data/prices.json` 共 152 条，后端和离线
mock 服务读同一个文件，不会出现"应用里一个价、测试里另一个价"。

### 后端：服务端菜谱库与绑定

```
RecipeLibrary.eligible()  →  MenuPlanner.select()  →  模型写文案  →  RecipeBinder.bind()
     按忌口/辣度筛菜           按预算挑菜、定份量          描述/步骤/排餐        绑回库内菜、以库为准
```

`RecipeLibrary` 负责加载与过滤，`RecipeBinder` 负责把模型输出对齐回库里：自创的菜换成库内
相近的菜，重复的菜去重，食材和用量一律采用库里的值。模型只写它擅长的那部分。

### 后端：预算感知选菜

`MenuPlanner` 的取舍写在注释里：菜品固定之后，模型没法再"挑便宜的"来保预算，所以选菜必须
在价格已知的地方做。它按成本升序取可负担的前缀，在前缀内均匀取样保证多样性，任何子集的成本
都不会超过前缀本身。份量不够时就整体缩放到 `MIN_PORTION_SCALE = 0.5` 为止。

### 后端：结构化输出

```java
MealPlan plan = spec.entity(MealPlan.class);
```

`BeanOutputConverter` 依据 `MealPlan` record 的定义生成 JSON Schema，把模型输出强制转成对象。
不是从自由文本里正则抠 JSON，是有类型保证的。

### 后端：价格来源与快照

`IngredientPrice` 把"实际包装计价"和"官方参考价"分开存：官方日报按公斤报价，但鸡蛋是按
`10个` 卖的，直接把公斤价写进 `10个` 的包装会让所有按"个"计的用量算不出钱。所以只有重量
包装才换算写入，计数/体积包装保留原包装价，官方价单独记在 `officialPricePerKg` 里作参考。

快照路径由 `PRICE_SNAPSHOT_PATH` 控制（默认 `data/price-snapshot.json`），留空即关闭持久化。

### 前端：卡片式菜谱 + 可勾选清单

Vue 3 + Vite，纯展示型 UI，不需要状态管理库。购物清单逐项勾选、实时统计已购/待购金额，
一键导出 TXT；缺价项会单独提示"成本合计未包含这些项目"，不把不完整的预算说成完整。

### 一处细节：金额只从结构化字段来

模型看不到合并后的购物清单，它写在总结里的金额一定是猜的。
后端不改写这些文案，而是直接把金额剥掉——改写分不清「单菜成本」和「全天总额」，
正则只会把两种数字都换成同一个值。

金额只从三个结构化字段渲染：按实际用量的 `estimatedShoppingCost`、
按超市整包购买的 `shoppingPackCost`、用户给的 `budget`。屏幕上的每个数字都能溯源。

### 另一处细节：模型写用量的三种习惯

同一个模型，同一轮对话里就能写出三种用量：

| 写法 | 例子 | 直接拿去算钱的后果 |
| --- | --- | --- |
| 绝对用量 | `300 g` | 正确 |
| 回显包装规格 | `1.0 × "500g"` | 少算 500 倍 |
| 千克数值配克单位 | `1.25 g` | 少算 1000 倍 |

后两种一出现，10 天 30 道菜的采购成本会从 ¥148 变成 **¥4.36**——这不是模型不听话，
而是后端拿「克」当成了「包」。

`QuantityNormalizer` 在合并和定价之前把每一行折算成**绝对用量 + 基准单位**，
并以价格库的包装规格为尺子判断「这个用量到底是不是写错了单位」。
同一份菜谱换三种写法，后端算出来的钱必须一样——这条断言写进了 `scripts/verify.sh`，CI 每次都会跑。

## 快速开始

### Docker Compose

```bash
export OPENAI_API_KEY=sk-xxxx
export OPENAI_BASE_URL=https://api.deepseek.com
export OPENAI_MODEL=deepseek-flash

docker compose up --build
```

打开 <http://localhost:5173>。官方价快照落在 `price-data` 卷里，容器重建也不会丢。

### 本地开发

```bash
# 后端
cd backend && mvn spring-boot:run

# 前端
cd frontend && npm install && npm run dev
```

### 没有 API Key？

仓库自带一个 OpenAI 兼容的 mock 服务，会**真的走一遍**「模型请求工具 → 工具返回价格 → 模型给出菜单」：

```bash
python tools/mock_openai_server.py --port 8095

cd backend && mvn spring-boot:run \
  -Dspring-boot.run.arguments="--spring.ai.openai.base-url=http://127.0.0.1:8095 --spring.ai.openai.api-key=mock --spring.ai.openai.chat.options.model=mock-model"
```

一键跑完整验证：

```bash
bash scripts/verify.sh      # 后端接口端到端验证（含菜谱库一致性与单位归一化断言）
bash scripts/ui-verify.sh   # 真实浏览器验证 + 截图
```

重录 README 里的演示动画：

```bash
RECORD=1 bash scripts/ui-verify.sh   # 起 mock + 后端 + 前端，录下真实界面帧
python tools/build_gif.py            # 把帧合成 docs/assets/demo.gif
```

## 支持的模型端点

任何 OpenAI 兼容协议的服务都可以，改三个环境变量即可：

| 服务 | `OPENAI_BASE_URL` | `OPENAI_MODEL` |
| --- | --- | --- |
| DeepSeek 官方（默认） | `https://api.deepseek.com` | `deepseek-flash` |
| OpenAI 兼容中转站 | `https://api.li1023.com` | `deepseek-v4.1-flash` |
| 阿里云百炼 | `https://dashscope.aliyuncs.com/compatible-mode` | `qwen-plus` |
| OpenAI（国内需代理） | `https://api.openai.com` | `gpt-4o-mini` |
| Ollama | `http://localhost:11434` | `qwen2.5:7b` |
| vLLM | `http://your-host:8000` | 你的模型名 |

> 默认使用 DeepSeek 官方端点，国内可直连，需在 platform.deepseek.com 充值。模型需要支持 function calling，`deepseek-flash`、`qwen-plus`、`gpt-4o` 等都可以。

## 项目结构

```
backend/                  Spring AI 后端
  src/main/java/com/mealplanner/
    tool/                 @Tool 函数、调用轨迹记录 advisor
    service/              菜谱库、预算选菜、绑定、归一化、价格快照
    model/                领域模型（record）
    controller/           REST 接口（规划 / 价格）
    unit/                 单位换算
    config/               ChatClient、Jackson、OpenAPI、CORS
  src/main/resources/data/
    recipes.json          75 道菜谱（权威用量）
    prices.json           152 条示例价
frontend/                 Vue 3 + Vite 前端
  src/components/         菜谱卡片、购物清单、表单
  scripts/                浏览器验证与录制脚本
docs/                     MkDocs 文档站点、OpenAPI、演示 GIF
tools/                    mock 模型服务、GIF 合成
scripts/                  本地运行与验证脚本
data/                     运行期价格快照
.github/workflows/        CI、发版、安全扫描
```

## 文档

| 文档 | 地址 |
| --- | --- |
| 文档站点 | <https://ciqian-04.github.io/AI-Meal-Planner/> |
| Swagger UI | <http://localhost:8080/swagger-ui.html> |
| OpenAPI 规范 | <http://localhost:8080/v3/api-docs> |

- [快速开始](docs/quickstart.md) —— 配置模型、跑起来
- [架构设计](docs/architecture.md) —— Function Calling 的实现细节与踩坑记录
- [API 参考](docs/api.md) —— 完整接口定义（含 `priceSource` / `priceSummary`）
- [开发指南](docs/development.md) —— 怎么改菜谱库、怎么加工具函数
- [运维与发布](docs/operations.md) —— Docker、发版、安全扫描

## 工程化

| 能力 | 实现 |
| --- | --- |
| 运行 | Docker Compose（多阶段构建）、Dev Container |
| CI | GitHub Actions：后端测试、前端类型检查、端到端接口验证、镜像构建 |
| 发版 | Release Please + Conventional Commits，自动打 tag、发 Release、推镜像到 GHCR |
| 安全扫描 | CodeQL（SAST）、Trivy（镜像漏洞）、Gitleaks（密钥泄露）、Dependency Review（依赖变更） |
| 文档 | MkDocs Material → GitHub Pages，springdoc → OpenAPI |

## 踩过的坑

记录在 [架构设计文档](docs/architecture.md) 里，最值得说的几个：

**1. 只注册工具不注册 `ToolCallAdvisor`，工具永远不会被执行。**
Spring AI 会把工具定义发给模型，但执行函数调用循环的是 `ToolCallAdvisor`。
少了它，模型会一直请求工具，却拿不到结果。

**2. 想拿到函数调用轨迹，不能直接读最终的 `ChatResponse`。**
`ToolCallAdvisor` 内部会 `copy(this)` 重建 advisor 链再循环调用模型，
最终返回的响应只包含**最后一轮**，中间的 tool calls 已经丢了。
解法是挂一个 order 排在 `ToolCallAdvisor` **之后**的 advisor 逐轮记录——
而且别覆盖它的 `adviseCall()`，否则 `BaseAdvisor` 默认的 `after()` 就不会被调用。

**3. 工具的执行结果不在请求它的那一轮响应里。**
工具输出会作为一条 `role=tool` 消息追加进对话，跟**下一次**请求一起回来。
所以记录结果要在 advisor 的 `before()` 里读 `ToolResponseMessage`，再回填到上一条调用记录上。

**4. 菜谱固定之后，预算会突然不够用。**
让模型自由发挥时它天然挑便宜的菜；换成 75 道固定菜谱后，中位数一道就要 15 元，9 道菜直接
超 100 元。预算必须在选菜阶段用已知价格算，而不是等模型排完再回头砍。

**5. 单位族一旦被写坏，整单金额会无声归零。**
把鸡蛋的 `10个` 包装改成按公斤计价后，所有"3 个"的用量都变成 0 元，页面看起来一切正常。
现在官方价只写进重量包装，计数/体积包装保留原包装价，并有单测兜住这个边界。

## 参与贡献

提交信息用 [Conventional Commits](https://www.conventionalcommits.org/)，Release Please 依赖它判断版本号。

```bash
cd backend && mvn -B -ntp verify      # 后端测试
cd frontend && npm run type-check     # 前端类型检查
bash scripts/verify.sh                # 不起浏览器，验证接口端到端
bash scripts/ui-verify.sh             # 真浏览器跑一遍完整操作
```

- [贡献指南](CONTRIBUTING.md) —— 开发流程、代码风格、文档同步要求
- [行为准则](CODE_OF_CONDUCT.md)
- [安全策略](SECURITY.md) —— 怎么报漏洞，以及**部署到公网前必须做的事**

## License

[Apache-2.0](LICENSE)
