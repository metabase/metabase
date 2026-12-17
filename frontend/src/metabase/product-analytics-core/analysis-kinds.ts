import { match } from "ts-pattern";
import { t } from "ttag";

import * as Lib from "metabase-lib";
import {
  type Database,
  type IconName,
  PRODUCT_ANALYTICS_KINDS,
  type ProductAnalyticsKind,
} from "metabase-types/api";

export type AnalysisKindInfo = {
  kind: ProductAnalyticsKind;
  name: string;
  icon: IconName;
};

export const getAnalysisKindInfo = (
  kind: ProductAnalyticsKind,
): AnalysisKindInfo =>
  match(kind)
    .returnType<AnalysisKindInfo>()
    .with("habit", () => ({ kind, name: t`Habit`, icon: "history" }))
    .with("cohorts", () => ({ kind, name: t`Cohort retention`, icon: "grid" }))
    .exhaustive();

/** Every kind of analysis, in the order menus list them. */
export const getAnalysisKinds = (): AnalysisKindInfo[] =>
  PRODUCT_ANALYTICS_KINDS.map(getAnalysisKindInfo);

export const getUnsupportedDatabaseMessage = () =>
  t`This table's database doesn't support this kind of analysis.`;

export const canDatabaseRunAnalysisKind = (
  database: Pick<Database, "features">,
  kind: ProductAnalyticsKind,
): boolean => {
  const features = database.features ?? [];
  return Lib.productAnalyticsRequiredFeatures(kind).every((feature) =>
    features.includes(feature),
  );
};

export const canDatabaseRunAnyAnalysisKind = (
  database: Pick<Database, "features">,
): boolean =>
  PRODUCT_ANALYTICS_KINDS.some((kind) =>
    canDatabaseRunAnalysisKind(database, kind),
  );
