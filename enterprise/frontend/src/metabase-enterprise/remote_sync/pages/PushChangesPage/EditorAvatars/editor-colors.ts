import { createContext, useMemo, useState } from "react";
import _ from "underscore";

import type { RemoteSyncDirtyItem, UserId } from "metabase-types/api";

export type EditorColors = ReadonlyMap<UserId, string>;

export const EditorColorsContext = createContext<EditorColors>(new Map());

// The most distinct ones first
const ACCENTS = [
  "accent0",
  "accent3",
  "accent1",
  "accent2",
  "accent5",
  "accent7",
  "accent6",
  "accent4",
] as const;

// How much of the accent is left after blending. A blend with the inverse of the page keeps the initials readable in
// both themes. Each step gives another set of colors once there are more editors than accents.
const ACCENT_PERCENTAGES = [60, 35, 85];

function getEditorColor(index: number): string {
  const accent = ACCENTS[index % ACCENTS.length];
  const round = Math.floor(index / ACCENTS.length);
  const percentage = ACCENT_PERCENTAGES[round % ACCENT_PERCENTAGES.length];
  return `color-mix(in srgb, var(--mb-color-${accent}) ${percentage}%, var(--mb-color-background_page-primary-inverse))`;
}

/**
 * A color for each person who changed one of the items, distinct for up to 24 people. People keep their color when the
 * items change, such as after a revert.
 */
export function useEditorColors(items: RemoteSyncDirtyItem[]): EditorColors {
  const [editorIds, setEditorIds] = useState<UserId[]>([]);
  const newEditorIds = _.uniq(
    items.flatMap((item) => item.changed_by.map((editor) => editor.id)),
  )
    .filter((id) => !editorIds.includes(id))
    .sort((a, b) => a - b);

  if (newEditorIds.length > 0) {
    setEditorIds([...editorIds, ...newEditorIds]);
  }

  return useMemo(
    () => new Map(editorIds.map((id, index) => [id, getEditorColor(index)])),
    [editorIds],
  );
}
