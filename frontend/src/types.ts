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
  /** 价格来源：官方批发价 或 项目示例价 */
  priceSource: string
  /** 价格来源日期，示例价为空 */
  priceDate: string | null
  /** 是否有可用于估算的价格 */
  priceKnown: boolean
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
  staplePreference: 'ANY' | 'RICE' | 'NOODLES'
}

/** 购物清单各项价格的来源统计，用于如实说明价格出处。 */
export interface PriceSourceSummary {
  officialCount: number
  sampleCount: number
  unknownCount: number
  latestOfficialDate: string | null
}

export interface PlanResponse {
  plan: MealPlan
  shoppingList: ShoppingItem[]
  toolCalls: ToolInvocation[]
  requestEcho: PlanRequest
  /** What the shopping trip costs when everything is bought in whole packs. */
  shoppingPackCost: number
  priceSummary: PriceSourceSummary
}
