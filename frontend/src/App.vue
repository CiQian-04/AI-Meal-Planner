<script setup lang="ts">
import { computed, ref } from 'vue'
import PlanForm from '@/components/PlanForm.vue'
import RecipeCard from '@/components/RecipeCard.vue'
import ShoppingList from '@/components/ShoppingList.vue'
import { createPlan, swapDish } from '@/api/client'
import { formatQuantity, shoppingKey } from '@/utils/format'
import type { PlanRequest, PlanResponse } from '@/types'

const loading = ref(false)
const error = ref('')
const response = ref<PlanResponse | null>(null)
const checkedItems = ref<Set<string>>(new Set())
const exportNotice = ref('')

/** Where the per-plan shopping progress is remembered. */
const CHECKED_PREFIX = 'meal-planner:checked:'
/** Where the recent plans are remembered. */
const HISTORY_KEY = 'meal-planner:plans'
const history = ref<PlanResponse[]>(loadHistory())

/** A stable key for one plan, so its checkmarks survive a reload. */
function planKey(current: PlanResponse): string {
  const names = current.plan.days.flatMap((day) => day.meals.map((meal) => meal.name)).join('|')
  const { days, budget, servings, pantry, budgetBasis } = current.requestEcho
  const base = `${days}:${budget}:${names}`
  return servings === 2 && !pantry?.length && budgetBasis !== 'pack'
    ? base : JSON.stringify([base, servings, budgetBasis, [...(pantry ?? [])].sort()])
}

function loadChecked(key: string): Set<string> {
  try {
    const raw = localStorage.getItem(CHECKED_PREFIX + key)
    return raw ? new Set(JSON.parse(raw) as string[]) : new Set()
  }
  catch {
    return new Set()
  }
}

function saveChecked(key: string, items: Set<string>): void {
  try {
    localStorage.setItem(CHECKED_PREFIX + key, JSON.stringify([...items]))
  }
  catch {
    // Storage may be unavailable (private mode, quota); progress just will not persist.
  }
}

function loadHistory(): PlanResponse[] {
  try {
    const raw = localStorage.getItem(HISTORY_KEY)
    return raw ? (JSON.parse(raw) as PlanResponse[]) : []
  }
  catch {
    return []
  }
}

function saveHistory(next: PlanResponse[]): void {
  try {
    localStorage.setItem(HISTORY_KEY, JSON.stringify(next.slice(0, 5)))
  }
  catch {
    // History is a convenience, not a requirement.
  }
}

function progressFor(entry: PlanResponse) {
  const saved = loadChecked(planKey(entry))
  return new Set(entry.shoppingList.filter(item =>
    saved.has(shoppingKey(item)) || saved.has(item.name)).map(shoppingKey))
}

function restorePlan(entry: PlanResponse): void {
  wholePacks.value = entry.requestEcho.budgetBasis === 'pack'
  response.value = entry
  checkedItems.value = progressFor(entry)
  error.value = ''
  exportNotice.value = ''
}

const plan = computed(() => response.value?.plan ?? null)
const budget = computed(() => response.value?.requestEcho?.budget ?? 0)
const packCost = computed(() => response.value?.shoppingPackCost ?? 0)
const unknownPriceCount = computed(() => response.value?.priceSummary?.unknownCount ?? 0)
const costSummary = computed(() => response.value?.costSummary ?? null)
const budgetComplete = computed(() => costSummary.value?.complete ?? true)
const pricedItemCount = computed(() => (response.value?.shoppingList.length ?? 0) - unknownPriceCount.value)
const wholePacks = ref(false)
const canComparePacks = computed(() => response.value?.shoppingList.every(item => Number.isFinite(item.packCost)))
const usePacks = computed(() => wholePacks.value && !!canComparePacks.value)
const selectedCost = computed(() => usePacks.value ? packCost.value : plan.value?.estimatedShoppingCost ?? 0)
const overBudget = computed(() => selectedCost.value > budget.value)
const budgetUsage = computed(() => budget.value ? Math.round(selectedCost.value / budget.value * 100) : 0)

/**
 * Say where the prices actually came from instead of claiming they are all official:
 * only the lines the Ministry of Agriculture bulletin covers are official.
 */
const priceSourceNote = computed(() => {
  const summary = response.value?.priceSummary
  if (summary && !response.value?.shoppingList.length) return '家中已有全部食材，无需采购'
  if (summary && !pricedItemCount.value) return '本单暂无可用报价'
  if (!summary) {
    return '价格为项目内置示例价，未接入官方数据'
  }
  if (summary.officialCount === 0) {
    return `本单 ${summary.sampleCount} 项为项目示例价，官方批发价暂未覆盖`
  }
  const date = summary.latestOfficialDate ? `（${summary.latestOfficialDate}）` : ''
  const sample = summary.sampleCount > 0 ? `，${summary.sampleCount} 项为项目示例价` : ''
  return `本单 ${summary.officialCount} 项来自农业农村部批发价${date}${sample}`
})

function onSubmit(request: PlanRequest) {
  return updatePlan(() => createPlan(request))
}

function replaceMeal(dayIndex: number, mealIndex: number) {
  const current = response.value
  if (!current || loading.value) return
  const names = current.plan.days.flatMap(day => day.meals.map(meal => meal.name))
  const index = dayIndex * current.requestEcho.mealsPerDay + mealIndex
  return updatePlan(() => swapDish(current.requestEcho, names, index), current)
}

async function updatePlan(run: () => Promise<PlanResponse>, previous?: PlanResponse) {
  loading.value = true
  error.value = ''
  exportNotice.value = ''
  try {
    const created = await run()
    if (previous) {
      const kept = created.shoppingList.filter(item => checkedItems.value.has(shoppingKey(item))
        && previous.shoppingList.some(old => shoppingKey(old) === shoppingKey(item) && old.quantity >= item.quantity))
      checkedItems.value = new Set(kept.map(shoppingKey))
      saveChecked(planKey(created), checkedItems.value)
      response.value = created
    } else {
      restorePlan(created)
    }
    history.value = [created, ...history.value.filter((entry) => planKey(entry) !== planKey(created))].slice(0, 5)
    saveHistory(history.value)
  }
  catch (err) {
    error.value = err instanceof Error ? err.message : String(err)
  }
  finally {
    loading.value = false
  }
}

function toggleItem(name: string) {
  const next = new Set(checkedItems.value)
  if (next.has(name)) {
    next.delete(name)
  }
  else {
    next.add(name)
  }
  checkedItems.value = next
  if (response.value) saveChecked(planKey(response.value), next)
}

/** Build a plain-text shopping list from the current plan. */
function buildExportText(): string {
  const current = response.value
  if (!current) return ''

  const lines: string[] = []
  lines.push('购物清单')
  lines.push(`生成条件：${current.requestEcho.days} 天 / 预算 ¥${current.requestEcho.budget} / ${current.requestEcho.avoidSpicy ? '不吃辣' : '不限口味'}`)
  lines.push('')

  if (current.requestEcho.pantry?.length) lines.push('家中已有：' + current.requestEcho.pantry.join('、'))
  for (const day of current.plan.days) {
    lines.push(`【第 ${day.day} 天】`)
    for (const meal of day.meals) {
      lines.push(`  ${meal.name}（${meal.cookingMinutes} 分钟 / ${meal.servings} 人份）`)
      for (const ing of meal.ingredients) {
        lines.push(`    - ${ing.name} ${formatQuantity(ing.quantity, ing.unit)}`)
      }
    }
    lines.push('')
  }

  lines.push('【采购清单】' + (usePacks.value ? '整包' : '按用量') + '，缺价项不计入合计')
  for (const item of current.shoppingList) {
    const mark = checkedItems.value.has(shoppingKey(item)) ? '[x]' : '[ ]'
    lines.push(`${mark} ${item.name} ${formatQuantity(item.quantity, item.unit)}  ${item.priceKnown ? "¥" + (usePacks.value ? item.packCost : item.estimatedCost).toFixed(2) : "价格待定"}`)
  }
  lines.push('')
  lines.push(`合计：¥${current.plan.estimatedShoppingCost.toFixed(2)}（整包购买 ¥${current.shoppingPackCost.toFixed(2)}）/ 预算 ¥${current.requestEcho.budget}`)
  return lines.join('\n')
}

function download() {
  const text = buildExportText()
  const blob = new Blob([text], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `购物清单-${new Date().toISOString().slice(0, 10)}.txt`
  link.click()
  URL.revokeObjectURL(url)
  exportNotice.value = '已下载购物清单'
}

async function copyToClipboard() {
  const text = buildExportText()
  try {
    await navigator.clipboard.writeText(text)
    exportNotice.value = '已复制到剪贴板'
  }
  catch {
    exportNotice.value = '复制失败，请改用下载'
  }
}
</script>

<template>
  <header class="site-header">
    <div class="container header-inner">
      <a class="brand" href="#top" aria-label="好好吃饭，回到首页">
        <span class="brand-mark" aria-hidden="true">食</span>
        <span>好好吃饭<small>MEAL PLANNER</small></span>
      </a>
      <a class="preferences-link" href="#planner">饮食偏好与预算 <span aria-hidden="true">↗</span></a>
    </div>
  </header>

  <main id="top" class="container page-content">
    <section class="welcome">
      <div>
        <p class="eyebrow">A LITTLE MORE DELICIOUS, EVERY DAY</p>
        <h1>把一日三餐，安排得刚刚好。</h1>
        <p class="welcome-copy">告诉我们你的口味、预算和用餐人数，轻松规划一周菜单与采购清单。</p>
      </div>
      <div class="welcome-note" aria-hidden="true"><span>本周</span><strong>吃得<br>有计划</strong><i>✳</i></div>
    </section>

    <div v-if="error" class="alert alert-error" role="alert">{{ error }}</div>

    <section id="planner" class="planner-section">
      <PlanForm :loading="loading" @submit="onSubmit" />
    </section>

    <section v-if="history.length > 0" class="panel" style="margin-bottom: 18px">
      <h2 class="panel-title" style="font-size: 15px">
        最近计划
        <span class="badge">{{ history.length }} 份 · 勾选进度已保存</span>
      </h2>
      <div class="actions" style="margin-top: 8px">
        <button
          v-for="(entry, index) in history"
          :key="index"
          type="button"
          class="btn btn-ghost btn-sm"
          :disabled="loading" @click="restorePlan(entry)"
        >
          {{ entry.requestEcho.days }} 天 · ¥{{ entry.requestEcho.budget }} · {{ entry.plan.summary?.slice(0, 14) }}
        </button>
      </div>
    </section>

    <template v-if="plan">
      <section class="panel results-overview">
        <h2 class="panel-title">
          菜单总览
          <span class="badge">{{ plan.days.length }} 天 · {{ plan.summary }}</span>
        </h2>
        <p v-if="response?.requestEcho.pantry?.length">免采购（库存充足） · {{ response.requestEcho.pantry.join('、') }}</p>
        <label v-if="canComparePacks" class="actions">
          <input type="checkbox" v-model="wholePacks" data-testid="whole-packs" />
          按整包计算预算占用和清单金额
        </label>
        <div class="summary-grid">
          <div class="stat">
            <div class="stat-label">采购预算</div>
            <div class="stat-value">¥{{ budget.toFixed(2) }}</div>
          </div>
          <div class="stat">
            <div class="stat-label" :title="budgetComplete ? '按实际用量的已知成本' : '仅统计有价格的条目'">
              {{ budgetComplete ? '按用量估算' : '已知用量成本' }}
            </div>
            <div class="stat-value" :class="{ over: plan.estimatedShoppingCost > budget }">
              ¥{{ plan.estimatedShoppingCost.toFixed(2) }}
            </div>
          </div>
          <div class="stat">
            <div class="stat-label" title="按现有包装规格估算采购金额">整包采购</div>
            <div class="stat-value" :class="{ over: packCost > budget }">¥{{ packCost.toFixed(2) }}</div>
          </div>
          <div class="stat">
            <div class="stat-label">菜品总数</div>
            <div class="stat-value">
              {{ plan.days.reduce((sum, d) => sum + d.meals.length, 0) }}
            </div>
          </div>
          <div class="stat">
            <div class="stat-label">预算占用</div>
            <div class="stat-value" :class="overBudget ? 'over' : budgetComplete ? 'ok' : ''">{{ budgetUsage }}%</div>
          </div>
        </div>
        <div class="progress-track">
          <div
            class="progress-fill"
            :class="{ over: overBudget }"
            :style="{ width: `${Math.min(100, budgetUsage)}%` }"
          ></div>
        </div>
        <div v-if="!budgetComplete" class="alert alert-info" style="margin: 12px 0 0">
          已知成本 ¥{{ (costSummary?.knownCost ?? 0).toFixed(2) }} 只统计了有价格的 {{ pricedItemCount }} 项；
          另有 {{ unknownPriceCount }} 项缺价，合计未包含，预算结论不完整，请核实价格后再采购。
        </div>
        <div v-if="overBudget" class="alert alert-info" style="margin: 12px 0 0">
          {{ usePacks ? '整包采购' : '按用量估算' }}超出预算 ¥{{ (selectedCost - budget).toFixed(2) }}。
        </div>
        <div v-else-if="packCost > budget" class="alert alert-info">
          整包采购预计超出预算 ¥{{ (packCost - budget).toFixed(2) }}。
        </div>
        <div class="shop-qty">
          批发价和示例价仅供估算，门店零售价可能不同。
        </div>
        <ul v-if="plan.tips?.length" class="tips">
          <li v-for="(tip, index) in plan.tips" :key="index">{{ tip }}</li>
        </ul>
      </section>

      <section class="panel recipes-section">
        <h2 class="panel-title">
          菜谱安排
          <span class="badge">共 {{ plan.days.length }} 天</span>
        </h2>
        <div v-for="(day, dayIndex) in plan.days" :key="day.day">
          <div class="day-header">
            <h3>第 {{ day.day }} 天 · {{ day.label }}</h3>
            <span class="cost">用量成本（含库存） ¥{{ day.estimatedCost.toFixed(2) }}</span>
          </div>
          <div class="recipe-grid">
            <RecipeCard v-for="(meal, index) in day.meals" :key="`${day.day}-${index}`" :recipe="meal"
              :disabled="loading" @swap="replaceMeal(dayIndex, index)" />
          </div>
        </div>
      </section>

      <section class="panel shopping-section">
        <h2 class="panel-title">
          购物清单
          <span class="badge">{{ response?.shoppingList.length ?? 0 }} 项</span>
        </h2>
        <div class="shopping-layout">
          <ShoppingList :whole-packs="usePacks" :items="response!.shoppingList" :checked="checkedItems" @toggle="toggleItem" />
          <aside>
            <div class="side-card">
              <h4>导出</h4>
              <div class="actions" style="margin-top: 0">
                <button type="button" class="btn btn-primary btn-sm" @click="download">下载 TXT</button>
                <button type="button" class="btn btn-ghost btn-sm" @click="copyToClipboard">复制</button>
              </div>
              <div v-if="exportNotice" style="margin-top: 9px; font-size: 13px; color: var(--accent)">
                {{ exportNotice }}
              </div>
            </div>

            <div class="side-card" style="margin-top: 14px">
              <h4>模型调用的函数</h4>
              <div v-if="!response?.toolCalls?.length" style="font-size: 13px; color: var(--text-muted)">
                本次未记录到函数调用
              </div>
              <div v-for="(call, index) in response?.toolCalls ?? []" :key="index" class="tool-call">
                <span class="name">{{ call.tool }}</span>
                <div style="color: var(--text-muted); margin-top: 3px">{{ call.arguments }}</div>
                <details v-if="call.result" class="tool-result">
                  <summary>查看返回结果</summary>
                  <pre>{{ call.result }}</pre>
                </details>
              </div>
              <div style="font-size: 12px; color: var(--text-muted); margin-top: 8px">
                共 {{ response?.toolCalls?.length ?? 0 }} 次调用
              </div>
            </div>
          </aside>
        </div>
      </section>
    </template>

      <div v-else-if="!loading" class="panel empty">
      <div class="empty-icon">🍜</div>
      <div>填写上方条件，点击「生成菜谱」开始规划</div>
    </div>

    <footer class="footer">
      <a href="/swagger-ui.html">服务说明</a> · 好好吃饭，从认真计划开始
      <small class="price-source-note">{{ priceSourceNote }}</small>
    </footer>
  </main>
</template>
