import type { ColorName } from "metabase/ui/colors/types";
import type { IconName } from "metabase-types/api";

export const MODERATION_STATUS = {
  verified: "verified",
};

export const MODERATION_STATUS_ICONS = new Map<
  string | null,
  { name: IconName; color: ColorName }
>([
  ["verified", { name: "verified", color: "core-brand" }],
  ["verified_filled", { name: "verified_filled", color: "core-brand" }],
  [null, { name: "close", color: "text-secondary" }],
]);
