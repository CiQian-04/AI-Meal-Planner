#!/usr/bin/env bash
# End-to-end verification of the backend against the bundled mock OpenAI server.
#
# Everything runs inside one shell session on purpose: background processes from a previous
# command are not reachable in this sandbox, so the mock, the backend and the HTTP calls all
# have to share a single session.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MOCK_PORT="${MOCK_PORT:-8095}"
BACKEND_PORT="${BACKEND_PORT:-8080}"
OUT="${OUT:-$(mktemp -d 2>/dev/null || echo /tmp/meal-planner-$$)}"
mkdir -p "$OUT"

# Python runs on Windows and needs the native path, not the Git Bash one.
if command -v cygpath > /dev/null 2>&1; then
  WIN_OUT="$(cygpath -w "$OUT")"
  STYLE_FILE="$(cygpath -w "$OUT/style.txt")"
else
  WIN_OUT="$OUT"
  STYLE_FILE="$OUT/style.txt"
fi

# A fixed seed keeps the mock deterministic, so the same dishes are served for every request and
# the cost of the different notations can be compared against each other.
export MOCK_SEED="${MOCK_SEED:-4}"
echo plain > "$OUT/style.txt"

# On this Windows host the JDK and Maven live outside PATH. On CI both are already set up,
# so only prepend them when they actually exist.
LOCAL_JDK="/c/Program Files/Java/jdk-21"
LOCAL_MAVEN="/c/Users/${USER:-$(id -un)}/.workbuddy-ai/binaries/apache-maven-3.9.9/bin"
if [[ -z "${JAVA_HOME:-}" && -d "$LOCAL_JDK" ]]; then
  export JAVA_HOME="$LOCAL_JDK"
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  if command -v cygpath >/dev/null 2>&1; then
    JAVA_HOME="$(cygpath -u "$JAVA_HOME")"
  fi
  export PATH="$JAVA_HOME/bin:$PATH"
fi
[[ -d "$LOCAL_MAVEN" ]] && export PATH="$LOCAL_MAVEN:$PATH"
java -version 2>&1 | head -1

cleanup() {
  [[ -n "${BACKEND_PID:-}" ]] && kill "$BACKEND_PID" 2>/dev/null
  [[ -n "${MOCK_PID:-}" ]] && kill "$MOCK_PID" 2>/dev/null
}
trap cleanup EXIT

fail=0
step() { printf '\n=== %s ===\n' "$1"; }
check() {
  if [[ "$1" == "0" ]]; then printf '  [PASS] %s\n' "$2"; else printf '  [FAIL] %s\n' "$2"; fail=1; fi
}

step "启动 mock OpenAI server (:$MOCK_PORT)"
MOCK_STYLE_FILE="$STYLE_FILE" python -u "$ROOT/tools/mock_openai_server.py" --port "$MOCK_PORT" > "$OUT/mock.log" 2>&1 &
MOCK_PID=$!
for _ in $(seq 1 40); do
  curl -fsS "http://127.0.0.1:$MOCK_PORT/v1/models" > /dev/null 2>&1 && break
  sleep 0.5
done
curl -fsS "http://127.0.0.1:$MOCK_PORT/v1/models" > /dev/null 2>&1
check $? "mock server 已就绪"

step "启动后端 (:$BACKEND_PORT)"
# Release Please bumps the version in pom.xml, so the jar name changes with every release.
# Pick the newest jar: `find | head -n 1` is not ordered, so a stale jar left in target/
# would be started instead of the one just built.
JAR="$(ls -t "$ROOT/backend"/target/meal-planner-backend-*.jar 2>/dev/null | grep -v '/original-' | head -n 1)"
[[ -n "$JAR" ]] || { echo "backend jar not found; run mvn package first"; exit 1; }
java -Dfile.encoding=UTF-8 -jar "$JAR" \
  --mealplanner.prices.moa-sync.enabled=false --mealplanner.prices.snapshot-path= \
  --server.port="$BACKEND_PORT" \
  --spring.ai.openai.base-url="http://127.0.0.1:$MOCK_PORT" \
  --spring.ai.openai.api-key=mock \
  --spring.ai.openai.chat.options.model=mock-model \
  > "$OUT/backend.log" 2>&1 &
BACKEND_PID=$!
for _ in $(seq 1 80); do
  curl -fsS "http://127.0.0.1:$BACKEND_PORT/actuator/health" > /dev/null 2>&1 && break
  sleep 0.5
done
curl -fsS "http://127.0.0.1:$BACKEND_PORT/actuator/health" > /dev/null 2>&1
if [[ $? -ne 0 ]] || ! kill -0 "$BACKEND_PID" 2>/dev/null; then
  tail -20 "$OUT/backend.log"
  exit 1
fi
check 0 "后端健康检查通过"

step "POST /api/v1/plans （3 天 / 不吃辣 / 预算 100 元）"
code=$(curl -s --max-time 120 -o "$OUT/plan.json" -w '%{http_code}' \
  -X POST "http://127.0.0.1:$BACKEND_PORT/api/v1/plans" \
  -H 'Content-Type: application/json' \
  -d '{"days":3,"avoidSpicy":true,"budget":100,"mealsPerDay":3,"servings":2,"preferences":["\u6e05\u6de1"],"excludedIngredients":[]}')
echo "  HTTP $code"
check "$([ "$code" = "200" ] && echo 0 || echo 1)" "规划接口返回 200"

if [[ "$code" == "200" ]]; then
  python - "$WIN_OUT/plan.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
plan = d["plan"]
print(f"  toolCalls       : {len(d.get('toolCalls', []))} 次")
for c in d.get("toolCalls", []):
    print(f"     -> {c['tool']}({c['arguments'][:80]})")
print(f"  days           : {len(plan['days'])}")
for day in plan["days"]:
    print(f"     第{day['day']}天 {day['label']}: {[m['name'] for m in day['meals']]}  ¥{day['estimatedCost']}")
print(f"  shoppingList    : {len(d['shoppingList'])} 项")
for i in d["shoppingList"][:6]:
    print(f"     {i['name']} {i['quantity']}{i['unit']} ¥{i['estimatedCost']} ({i['category']})")
print(f"  shoppingCost    : ¥{plan['estimatedShoppingCost']}")
print(f"  summary         : {plan['summary']}")
print(f"  tips            : {len(plan.get('tips', []))} 条")
spicy = {m["spicyLevel"] for day in plan["days"] for m in day["meals"]}
print(f"  spicyLevel set  : {spicy}")
PY
  echo
  python - "$WIN_OUT/plan.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
plan = d["plan"]
ok = True
def check(cond, msg):
    global ok
    print(f"  [{'PASS' if cond else 'FAIL'}] {msg}")
    ok = ok and cond
check(len(d.get("toolCalls", [])) > 0, "模型发起了 Function Calling（toolCalls 非空）")
check(all(c.get("result") for c in d.get("toolCalls", [])), "每次工具调用的返回值都被记录")
check(len(plan["days"]) == 3, "返回 3 天菜单")
check(len(d["shoppingList"]) > 0, "购物清单非空")
check(plan["estimatedShoppingCost"] > 0, "采购成本已计算")
check(plan["estimatedShoppingCost"] <= 100, f"采购成本未超预算（¥{plan['estimatedShoppingCost']} <= 100）")
import re
amounts_in_summary = re.findall(r"[¥￥]\s*\d+(?:\.\d+)?|\d+(?:\.\d+)?\s*元", plan["summary"])
check(not amounts_in_summary,
      f"summary 不含模型自造的金额（结构化字段 ¥{plan['estimatedShoppingCost']:.2f} 才是权威值）")
check(any(f"{plan['estimatedShoppingCost']:.2f}" in tip for tip in plan.get("tips", [])),
      "tips 末条由后端补上权威金额")
check({m["spicyLevel"] for day in plan["days"] for m in day["meals"]} == {"none"}, "所有菜品均不辣")
check(all(day["meals"] for day in plan["days"]), "每天都有菜品")
sys.exit(0 if ok else 1)
PY
  check $? "响应内容断言"
else
  echo "  --- 后端错误日志 ---"
  grep -iE "Exception|Caused by" "$OUT/backend.log" | head -10
  check 1 "规划接口调用"
fi

step "同一份菜谱换三种计量写法，采购成本必须一致"
# The mock writes the very same amounts in three notations: plain grams, "a fraction of the
# 500 g pack" and "kilograms wearing a gram label". The backend has to normalise all of them,
# otherwise the price estimate is off by a factor of 500 or 1000.
plan_cost() {
  python -c "import json,sys;print(json.load(open(sys.argv[1],encoding='utf-8'))['plan']['estimatedShoppingCost'])" "$1" 2>/dev/null || echo "0"
}
plain_cost=$(plan_cost "$WIN_OUT/plan.json")
echo pack > "$OUT/style.txt"
curl -s --max-time 120 -o "$OUT/plan-pack.json" -X POST "http://127.0.0.1:$BACKEND_PORT/api/v1/plans" \
  -H 'Content-Type: application/json' \
  -d '{"days":3,"avoidSpicy":true,"budget":100,"mealsPerDay":3,"servings":2,"preferences":["\u6e05\u6de1"],"excludedIngredients":[]}' > /dev/null
pack_cost=$(plan_cost "$WIN_OUT/plan-pack.json")
echo kg > "$OUT/style.txt"
curl -s --max-time 120 -o "$OUT/plan-kg.json" -X POST "http://127.0.0.1:$BACKEND_PORT/api/v1/plans" \
  -H 'Content-Type: application/json' \
  -d '{"days":3,"avoidSpicy":true,"budget":100,"mealsPerDay":3,"servings":2,"preferences":["\u6e05\u6de1"],"excludedIngredients":[]}' > /dev/null
kg_cost=$(plan_cost "$WIN_OUT/plan-kg.json")
echo plain > "$OUT/style.txt"
echo "  绝对用量 ¥$plain_cost / 包装规格 ¥$pack_cost / 千克数值 ¥$kg_cost"
same=$(python -c "
import sys
values = [float(v) for v in sys.argv[1:4]]
print(0 if min(values) > 0 and max(values) - min(values) <= 0.05 else 1)" "$plain_cost" "$pack_cost" "$kg_cost")
check "$same" "三种计量写法算出的采购成本一致"

step "菜谱库的用量是权威值，模型改不坏"
python - "$WIN_OUT/plan-kg.json" "$ROOT/backend/src/main/resources/data/recipes.json" <<'PY'
import json, sys

COUNT_UNITS = {"个", "只", "枚", "颗", "根", "片", "张", "块", "条", "瓣", "棵", "头", "包"}

def canonical(unit):
    """计数单位会被归一化成「个」，重量与体积保持原样。"""
    return "个" if unit in COUNT_UNITS else unit

plan = json.load(open(sys.argv[1], encoding="utf-8"))["plan"]
library = {r["name"]: r for r in json.load(open(sys.argv[2], encoding="utf-8"))["recipes"]}

ok = True
checked = 0
for day in plan["days"]:
    for meal in day["meals"]:
        template = library.get(meal["name"])
        if template is None:
            print(f"  [FAIL] 菜品 {meal['name']} 不在菜谱库里")
            ok = False
            continue
        expected = {i["name"]: (i["quantity"], canonical(i["unit"])) for i in template["ingredients"]}
        actual = {i["name"]: (i["quantity"], canonical(i["unit"])) for i in meal["ingredients"]}
        for name, (quantity, unit) in expected.items():
            if name not in actual:
                print(f"  [FAIL] {meal['name']} 缺少食材 {name}")
                ok = False
                continue
            got_quantity, got_unit = actual[name]
            if abs(got_quantity - quantity) > 0.01 or got_unit != unit:
                print(f"  [FAIL] {meal['name']} 的 {name} 应为 {quantity}{unit}，实际 {got_quantity}{got_unit}")
                ok = False
        checked += 1

names = [m["name"] for day in plan["days"] for m in day["meals"]]
if len(names) != len(set(names)):
    print(f"  [FAIL] 菜单里有重复菜名: {names}")
    ok = False
else:
    print(f"  [PASS] {len(names)} 道菜互不重复")

print(f"  [{'PASS' if ok else 'FAIL'}] {checked} 道菜的用量与菜谱库一致（模型无法篡改）")
sys.exit(0 if ok else 1)
PY
check $? "菜谱库用量为权威值"

step "GET /api/v1/prices/catalog"
code=$(curl -s --max-time 20 -o "$OUT/catalog.json" -w '%{http_code}' "http://127.0.0.1:$BACKEND_PORT/api/v1/prices/catalog")
count=$(python -c "import json,sys;print(json.load(open(sys.argv[1],encoding='utf-8'))['count'])" "$WIN_OUT/catalog.json" 2>/dev/null || echo 0)
echo "  HTTP $code, $count 种食材"
check "$([ "$code" = "200" ] && [ "$count" -gt 0 ] && echo 0 || echo 1)" "食材价格目录可访问"

step "GET /v3/api-docs"
code=$(curl -s --max-time 20 -o "$OUT/openapi.json" -w '%{http_code}' "http://127.0.0.1:$BACKEND_PORT/v3/api-docs")
paths=$(python -c "import json,sys;print(len(json.load(open(sys.argv[1],encoding='utf-8'))['paths']))" "$WIN_OUT/openapi.json" 2>/dev/null || echo 0)
echo "  HTTP $code, $paths 个 path"
check "$([ "$code" = "200" ] && [ "$paths" -gt 0 ] && echo 0 || echo 1)" "OpenAPI 文档已生成"

step "仓库内的 openapi.json 仍是最新契约"
python - "$WIN_OUT/openapi.json" "$ROOT/docs/openapi.json" <<'PY'
import json, sys

live = json.load(open(sys.argv[1], encoding="utf-8"))
committed = json.load(open(sys.argv[2], encoding="utf-8"))

ok = True
live_schemas = live.get("components", {}).get("schemas", {})
old_schemas = committed.get("components", {}).get("schemas", {})
for name, schema in live_schemas.items():
    fields = set(schema.get("properties", {}))
    old_fields = set(old_schemas.get(name, {}).get("properties", {}))
    missing = fields - old_fields
    if missing:
        print(f"  [FAIL] {name} 缺字段: {sorted(missing)}")
        ok = False
missing_paths = set(live.get("paths", {})) - set(committed.get("paths", {}))
if missing_paths:
    print(f"  [FAIL] 缺接口: {sorted(missing_paths)}")
    ok = False
if ok:
    print(f"  [PASS] {len(live_schemas)} 个模型、{len(live.get('paths', {}))} 个接口与仓库文档一致")
sys.exit(0 if ok else 1)
PY
check $? "openapi.json 未过期"

step "参数校验（非法输入应返回 400）"
code=$(curl -s --max-time 20 -o /dev/null -w '%{http_code}' \
  -X POST "http://127.0.0.1:$BACKEND_PORT/api/v1/plans" \
  -H 'Content-Type: application/json' -d '{"days":99,"avoidSpicy":true,"budget":-5}')
check "$([ "$code" = "400" ] && echo 0 || echo 1)" "非法参数返回 400（实际 $code）"

printf '\n============================\n'
if [[ $fail -eq 0 ]]; then
  echo "  全部检查通过"
else
  echo "  存在失败项"
fi
printf '============================\n'
exit $fail
