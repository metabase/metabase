import { useState } from "react";

export function useSuggestionCursor(itemsKey: string) {
  const [index, setIndex] = useState(0);
  const [previousKey, setPreviousKey] = useState(itemsKey);
  if (previousKey !== itemsKey) {
    setPreviousKey(itemsKey);
    setIndex(0);
  }
  return [index, setIndex] as const;
}
