import type { PrototypeSetting } from "./types";

/** How large every new card that shows data starts, in grid columns and rows. */
export const NEW_CARD_SIZE = { width: 8, height: 6 };

/**
 * The settings of the current prototype, in the order the prototype settings
 * submenu shows them. Each prototype branch lists its own settings here and
 * reads them with `usePrototypeSetting`. See PROTOTYPE.md.
 */
export const PROTOTYPE_SETTINGS: readonly PrototypeSetting[] = [];
