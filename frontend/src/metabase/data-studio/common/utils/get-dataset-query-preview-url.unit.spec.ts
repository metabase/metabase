import { getFirstStageFilters } from "__support__/server-mocks";
import { deserializeCardFromUrl } from "metabase/common/utils/card";
import type { DraftQuestionBuilder } from "metabase/metadata-store";
import {
  createRequiredFilterFixture,
  defaultFilterMatcher,
} from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { DatasetQuery } from "metabase-types/api";
import { ORDERS } from "metabase-types/api/mocks/presets";

import { getDatasetQueryPreviewUrl } from "./get-dataset-query-preview-url";

describe("getDatasetQueryPreviewUrl", () => {
  it("applies the table's required filter default (and not its default segment) to the preview URL", () => {
    const {
      metadata,
      provider,
      tableQuery: baseQuery,
    } = createRequiredFilterFixture();
    const totalColumn = checkNotNull(Lib.fieldMetadata(provider, ORDERS.TOTAL));
    const definition: DatasetQuery = Lib.toJsQuery(
      Lib.filter(
        baseQuery,
        0,
        Lib.numberFilterClause({
          operator: ">",
          column: totalColumn,
          values: [50],
        }),
      ),
    );
    const buildQuestion: DraftQuestionBuilder = (opts) =>
      Question.create({ ...opts, metadata });

    const url = getDatasetQueryPreviewUrl(definition, buildQuestion);
    expect(url).toBeDefined();
    const [, hash = ""] = checkNotNull(url).split("#");
    const card = deserializeCardFromUrl(hash);

    expect(getFirstStageFilters(card.dataset_query)).toEqual([
      [">", expect.anything(), ["field", expect.anything(), ORDERS.TOTAL], 50],
      defaultFilterMatcher(ORDERS.CREATED_AT),
    ]);
  });
});
