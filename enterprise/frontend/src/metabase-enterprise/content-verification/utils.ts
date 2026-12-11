import { match } from "ts-pattern";
import { t } from "ttag";

import type { Card } from "metabase-types/api";

export const getVerifyCardTitle = (card: Card): string =>
  match(card.type)
    .with("question", () => t`Verify this question`)
    .with("model", () => t`Verify this model`)
    .with("metric", () => t`Verify this metric`)
    .with("product-analysis", () => t`Verify this analysis`)
    .exhaustive();
