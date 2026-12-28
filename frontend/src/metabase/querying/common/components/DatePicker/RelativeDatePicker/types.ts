import type { RelativeIntervalDirection } from "metabase/date-filters";

export interface Tab {
  label: string;
  direction: RelativeIntervalDirection;
}
