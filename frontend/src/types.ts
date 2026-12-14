/** Shared types mirroring the backend DTOs. */

export interface Ingredient {
  name: string
  quantity: number
  unit: string
  estimatedCostPerUnit: number | null
}

export interface Recipe {
  name: string
  description: string
  cookingMinutes: number
  servings: number
  category: string
  spicyLevel: string
  ingredients: Ingredient[]
  steps: string[]
}

export interface DayPlan {
  day: number
  label: string
  meals: Recipe[]
  estimatedCost: number
}

export interface MealPlan {
  days: DayPlan[]
  estimatedTotalCost: number
  estimatedShoppingCost: number
  summary: string
  tips: string[]
  toolCallsUsed: string[]
}

export interface ShoppingItem {
  name: string
  quantity: number
  unit: string
  estimatedCost: number
  category: string
  usedIn: string[]
  /** 价格来源或缺价原因 */
  priceSource: string
  /** 价格来源日期，示例价为空 */
  priceDate: string | null
  /** 是否有可用于估算的价格 */
  priceKnown: boolean
  packCost: number
}

export interface ToolInvocation {
  tool: string
  arguments: string
  result: string
}

export interface PlanRequest {
  days: number
  avoidSpicy: boolean
  budget: number
  mealsPerDay: number
  servings: number
  preferences: string[]
  excludedIngredients: string[]
  budgetBasis?: 'exact' | 'pack'
  pantry?: string[]
  staplePreference: 'ANY' | 'RICE' | 'NOODLES'
}

/** 购物清单各项价格的来源统计，用于如实说明价格出处。 */
export interface PriceSourceSummary {
  officialCount: number
  sampleCount: number
  unknownCount: number
  latestOfficialDate: string | null
}

/** 成本口径与完整性：已知成本、缺价项、结论是否完整。 */
export interface CostSummary {
  /** 有价格的条目按实际用量合计 */
  knownCost: number
  /** 有价格的条目按整包购买合计 */
  knownPackCost: number
  /** 没有可用价格的条目数 */
  unknownCount: number
  /** 是否每一项都有价格 */
  complete: boolean
  /** 预算比较口径：exact（按用量）或 pack（按整包） */
  basis: 'exact' | 'pack'
}

export interface PlanResponse {
  plan: MealPlan
  shoppingList: ShoppingItem[]
  toolCalls: ToolInvocation[]
  requestEcho: PlanRequest
  /** What the shopping trip costs when everything is bought in whole packs. */
  shoppingPackCost: number
  priceSummary: PriceSourceSummary
  costSummary: CostSummary
}
