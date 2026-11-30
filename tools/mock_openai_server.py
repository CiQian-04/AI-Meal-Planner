#!/usr/bin/env python3
"""
Mock OpenAI-compatible server used to verify the Spring AI integration offline.

It implements just enough of the ``/v1/chat/completions`` contract for Spring AI to
drive a real function-calling round trip:

1. When the request carries ``tools`` and no tool result yet, the server answers with a
   ``tool_calls`` payload (the model asking for ingredient prices).
2. When the request already contains a ``tool`` role message, the server returns the final
   content: a JSON meal plan built from the prices the tool actually returned.

That second step matters: the plan's numbers come from the tool result, so a broken
tool implementation shows up as wrong costs in the response instead of passing silently.

Usage::

    python tools/mock_openai_server.py --port 8090
    OPENAI_BASE_URL=http://localhost:8090 OPENAI_API_KEY=mock OPENAI_MODEL=mock-model
"""

from __future__ import annotations

import argparse
import json
import os
import random
import re
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# The price table and the dish library are shared with the backend, so the mock can never
# drift from what the application serves.
DATA_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "backend", "src", "main", "resources", "data")


def _load_json(filename: str):
    path = os.path.normpath(os.path.join(DATA_DIR, filename))
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


PRICE_DB = {
    name: (entry["unit"], float(entry["unitPrice"]), entry["category"])
    for name, entry in _load_json("prices.json").items()
}

# Recipes are picked per day so the generated plan looks like a real menu.
RECIPE_TEMPLATES = [
    {
        "name": r["name"],
        "description": r["description"],
        "category": r["category"],
        "cookingMinutes": r["cookingMinutes"],
        "ingredients": [(i["name"], i["quantity"], i["unit"]) for i in r["ingredients"]],
        "steps": r["steps"],
    }
    for r in _load_json("recipes.json")["recipes"]
]


def price_for(name: str):
    return PRICE_DB.get(name.strip())


# The mock can deliberately write the quantities the way a real model sometimes does: as a
# fraction of the pack it just looked up, or as kilogram numbers wearing a gram label. The
# backend has to normalise all three notations to the same shopping list.
STYLE_FILE = os.environ.get("MOCK_STYLE_FILE", "")


def current_style() -> str:
    """The notation the mock writes its quantities in."""
    if STYLE_FILE:
        try:
            with open(STYLE_FILE, encoding="utf-8") as handle:
                value = handle.read().strip().lower()
            if value in ("plain", "pack", "kg"):
                return value
        except OSError:
            pass
    return (os.environ.get("MOCK_STYLE") or "plain").strip().lower()


def restyle(name: str, quantity: float, unit: str):
    """Rewrite an amount in the notation the current mock style asks for."""
    style = current_style()
    if style == "plain":
        return quantity, unit

    entry = price_for(name)
    if entry is None:
        return quantity, unit
    pack_size = entry[0]

    if style == "pack":
        # "1.0 x 500g": the model echoes the pack it just looked up.
        _, pack_base = parse_unit(pack_size)
        base = quantity * (parse_unit(unit)[1] if parse_unit(unit)[0] else 1.0)
        if pack_base <= 0:
            return quantity, unit
        return round(base / pack_base, 4), pack_size

    if style == "kg":
        # "0.3 g": the model did the maths in kilograms but labelled the unit in grams.
        kind, size = parse_unit(unit)
        if kind in ("weight", "volume") and size == 1.0:
            return round(quantity / 1000.0, 6), unit
    return quantity, unit


# Mirrors the Java UnitConverter: weight -> grams, volume -> millilitres, countable -> items.
UNIT_FACTORS = {
    "g": ("weight", 1.0),
    "克": ("weight", 1.0),
    "kg": ("weight", 1000.0),
    "千克": ("weight", 1000.0),
    "公斤": ("weight", 1000.0),
    "ml": ("volume", 1.0),
    "毫升": ("volume", 1.0),
    "l": ("volume", 1000.0),
    "升": ("volume", 1000.0),
}
COUNT_UNITS = {"个", "只", "枚", "颗", "根", "片", "张", "块", "条", "瓣", "棵", "头", "包"}


def parse_unit(raw: str):
    """Return (kind, base_size) for a unit string.

    A composite unit such as "500g" is a multiple of that pack, so its base size is the pack
    size in base units; "g" on its own is simply one gram.
    """
    u = (raw or "").strip().lower()
    if not u:
        return None, 0.0
    match = re.match(r"^(\d+(?:\.\d+)?)(.*)$", u)
    if match:
        head, tail = match.group(1), match.group(2).strip()
        kind, factor = simple_unit(tail)
        if kind:
            return kind, float(head) * factor
        return None, 0.0
    return simple_unit(u)


def simple_unit(u: str):
    if u in UNIT_FACTORS:
        return UNIT_FACTORS[u]
    if u in COUNT_UNITS:
        return "count", 1.0
    return None, 0.0


def unit_cost(name: str, quantity: float, unit: str) -> float:
    """Cost of `quantity` of `unit` given the price table, mirroring the Java helper."""
    entry = price_for(name)
    if entry is None:
        return 0.0
    pack_size, pack_price, _ = entry

    kind, size = parse_unit(unit)
    pack_kind, pack_base = parse_unit(pack_size)
    if kind is None or pack_kind is None or kind != pack_kind or pack_base <= 0:
        return 0.0
    base = quantity * size
    return round(base / pack_base * pack_price, 2)


def build_tool_call(tool_name: str, arguments: dict) -> dict:
    return {
        "id": f"call_{uuid.uuid4().hex[:12]}",
        "type": "function",
        "function": {"name": tool_name, "arguments": json.dumps(arguments, ensure_ascii=False)},
    }


def build_plan(days: int, meals_per_day: int, budget: float, tool_results: list) -> dict:
    """Assemble the structured plan, pricing it with the values the tool returned."""
    # Only use prices that actually came back through the tool, so the mock mirrors reality.
    known = {}
    for result in tool_results:
        try:
            payload = json.loads(result)
        except (json.JSONDecodeError, TypeError):
            continue
        if isinstance(payload, list):
            for item in payload:
                if item.get("found"):
                    known[item["name"]] = item
        elif isinstance(payload, dict) and payload.get("found"):
            known[payload["name"]] = payload

    day_plans = []
    total = 0.0

    # Shuffle the whole recipe pool so every dish gets an equal chance of appearing.
    # Refill with a fresh shuffle only after the pool is exhausted, guaranteeing no
    # repeats within a cycle (75 dishes >> the typical 30 meals in a 10-day plan).
    # MOCK_SEED makes CI runs deterministic without affecting normal usage.
    rng = random.Random(os.environ.get("MOCK_SEED") or None)
    needed = days * meals_per_day
    pool = []
    while len(pool) < needed:
        batch = list(RECIPE_TEMPLATES)
        rng.shuffle(batch)
        pool.extend(batch)

    all_true = []
    for day in range(1, days + 1):
        meals = []
        day_cost = 0.0
        for _ in range(meals_per_day):
            template = pool.pop()

            ingredients = []
            meal_cost = 0.0
            for ing_name, qty, unit in template["ingredients"]:
                price = known.get(ing_name)
                unit_price = price["unitPrice"] if price else 0.0
                cost = unit_cost(ing_name, qty, unit)
                meal_cost += cost
                all_true.append((ing_name, qty, unit))
                out_qty, out_unit = restyle(ing_name, qty, unit)
                ingredients.append(
                    {
                        "name": ing_name,
                        "quantity": out_qty,
                        "unit": out_unit,
                        "estimatedCostPerUnit": unit_price,
                    }
                )

            meals.append(
                {
                    "name": template["name"],
                    "description": template["description"],
                    "cookingMinutes": template["cookingMinutes"],
                    "servings": 2,
                    "category": template["category"],
                    "spicyLevel": "none",
                    "ingredients": ingredients,
                    "steps": template["steps"],
                }
            )
            day_cost += meal_cost

        day_cost = round(day_cost, 2)
        total += day_cost
        day_plans.append(
            {
                "day": day,
                "label": f"第 {day} 天",
                "meals": meals,
                "estimatedCost": day_cost,
            }
        )

    shopping = {}
    for ing_name, qty, unit in all_true:
        entry = shopping.setdefault(ing_name, {"qty": 0.0, "unit": unit, "cost": 0.0})
        entry["qty"] += qty
        entry["cost"] += unit_cost(ing_name, qty, unit)

    shopping_cost = round(sum(v["cost"] for v in shopping.values()), 2)

    return {
        "days": day_plans,
        "estimatedTotalCost": round(total, 2),
        "estimatedShoppingCost": shopping_cost,
        "summary": f"{days} 天共 {days * meals_per_day} 道菜，全部清淡不辣，实测采购成本 ¥{shopping_cost:.2f}",
        "tips": [
            "食材采购价随季节浮动，实际以超市标价为准",
            "鸡胸肉和鸡蛋是本菜单的成本大头，可多买备用",
            "蔬菜建议当天买当天吃，减少浪费",
        ],
        "toolCallsUsed": [],
    }


def parse_user_prompt(messages: list) -> dict:
    """Recover the planning parameters from the user prompt the backend sends."""
    user_text = ""
    for message in messages:
        if message.get("role") == "user":
            user_text = message.get("content") or ""
            break

    def find_int(pattern, default):
        match = re.search(pattern, user_text)
        return int(match.group(1)) if match else default

    days = find_int(r"规划\s*(\d+)\s*天", 3)
    budget = find_int(r"预算[：:]\s*(\d+)", 100)
    meals = find_int(r"每天\s*(\d+)\s*道菜", 3)
    servings = find_int(r"用餐人数[：:]\s*(\d+)", 2)
    return {"days": days, "budget": budget, "mealsPerDay": meals, "servings": servings}


class Handler(BaseHTTPRequestHandler):
    server_version = "MockOpenAI/1.0"

    def log_message(self, fmt, *args):  # keep the console readable
        print(f"[mock-openai] {fmt % args}", flush=True)

    def _read_body(self) -> bytes:
        """Read the request body, handling both Content-Length and chunked encoding.

        Spring AI's RestClient sends chunked requests, so relying on Content-Length alone
        silently yields an empty body.
        """
        encoding = (self.headers.get("Transfer-Encoding") or "").lower()
        if "chunked" in encoding:
            chunks = []
            while True:
                size_line = self.rfile.readline().strip()
                if not size_line:
                    break
                try:
                    size = int(size_line.split(b";")[0], 16)
                except ValueError:
                    break
                if size == 0:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            return b"".join(chunks)

        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _send(self, payload: dict, status: int = 200):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.rstrip("/") in ("/v1/models", "/models"):
            self._send(
                {
                    "object": "list",
                    "data": [
                        {"id": "mock-model", "object": "model", "created": 0, "owned_by": "mock"}
                    ],
                }
            )
            return
        self._send({"error": {"message": f"unsupported path {self.path}"}}, 404)

    def do_POST(self):
        if not self.path.rstrip("/").endswith("/chat/completions"):
            self._send({"error": {"message": f"unsupported path {self.path}"}}, 404)
            return

        length = int(self.headers.get("Content-Length", 0))
        raw_body = self._read_body()
        print(f"[mock-openai] body bytes={len(raw_body)}", flush=True)
        try:
            request = json.loads(raw_body or b"{}")
        except json.JSONDecodeError as ex:
            print(f"[mock-openai] undecodable body: {ex}", flush=True)
            self._send({"error": {"message": f"invalid JSON body: {ex}"}}, 400)
            return
        messages = request.get("messages", [])
        tools = request.get("tools") or []
        print(
            f"[mock-openai] roles={[m.get('role') for m in messages]} tools={len(tools)}",
            flush=True,
        )

        # Has the model already seen a tool result? Then it is time to answer for real.
        tool_messages = [m for m in messages if m.get("role") == "tool"]
        if tools and not tool_messages:
            tool_names = [t.get("function", {}).get("name") for t in tools]
            tool_name = "lookupIngredientPrices" if "lookupIngredientPrices" in tool_names else tool_names[0]

            # The model asks for the prices of the ingredients it is about to plan with.
            ingredients = ["番茄", "鸡蛋", "鸡胸肉", "西兰花", "土豆", "猪里脊", "香菇", "食用油"]
            arguments = {"names": ingredients}
            message = {
                "role": "assistant",
                "content": None,
                "tool_calls": [build_tool_call(tool_name, arguments)],
            }
            self._send(self._completion(message, finish_reason="tool_calls"))
            return

        if tool_messages:
            results = [m.get("content") or "" for m in tool_messages]
            params = parse_user_prompt(messages)
            plan = build_plan(params["days"], params["mealsPerDay"], params["budget"], results)
            message = {"role": "assistant", "content": json.dumps(plan, ensure_ascii=False)}
            self._send(self._completion(message, finish_reason="stop"))
            return

        # No tools configured: answer with a plain message so the endpoint stays usable.
        message = {"role": "assistant", "content": "mock server ready"}
        self._send(self._completion(message, finish_reason="stop"))

    def _completion(self, message: dict, finish_reason: str) -> dict:
        return {
            "id": f"chatcmpl-{uuid.uuid4().hex[:12]}",
            "object": "chat.completion",
            "created": 0,
            "model": "mock-model",
            "choices": [
                {
                    "index": 0,
                    "message": message,
                    "finish_reason": finish_reason,
                }
            ],
            "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
        }


def main():
    parser = argparse.ArgumentParser(description="Mock OpenAI-compatible server for offline testing")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--host", default="127.0.0.1")
    args = parser.parse_args()

    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"[mock-openai] listening on http://{args.host}:{args.port}/v1")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[mock-openai] stopped")
        server.shutdown()


if __name__ == "__main__":
    main()
