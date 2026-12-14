package com.mealplanner.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/** Ordered dish names, with a zero-based position in the flattened menu. */
public record SwapRequest(
		@NotNull @Valid PlanRequest request,
		@NotNull @Size(min = 1, max = 70) List<@NotBlank @Size(max = 80) String> dishes,
		@NotNull @Min(0) @Max(69) Integer index) {
}
