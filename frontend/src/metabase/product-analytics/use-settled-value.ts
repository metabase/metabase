import { useState } from "react";

/**
 * `value`, or while `isPending`, the value from before it was pending. A
 * rerun has no result until it finishes, so this keeps the last run's.
 */
export function useSettledValue<T>(value: T, isPending: boolean): T {
  const [settledValue, setSettledValue] = useState(value);
  if (!isPending && value !== settledValue) {
    setSettledValue(value);
  }
  return isPending ? settledValue : value;
}
