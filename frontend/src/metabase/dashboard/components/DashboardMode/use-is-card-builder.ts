import {
  VISUALIZATION_EDITOR_LAYOUT,
  usePrototypeSetting,
} from "metabase/prototype";

/**
 * PROTOTYPE: the "Card builder" variant of dashboard editing is on. It has the
 * Build / Style / Preview modes, the floating toolbar and the card sidebar
 * that builds a card's series. The other variant ("Sidebar") has none of it.
 */
export function useIsCardBuilder() {
  const [layout] = usePrototypeSetting(VISUALIZATION_EDITOR_LAYOUT);
  return layout === "card-builder";
}
