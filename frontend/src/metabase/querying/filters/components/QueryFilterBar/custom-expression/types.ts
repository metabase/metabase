import type { Ref } from "react";

import type {
  ExternalEditorExitGuard,
  ExternalEditorProps,
} from "metabase/filter-bar";
import type {
  FormulaDraft,
  FormulaDraftQuery,
} from "metabase/querying/components/expressions/FormulaDraftEditor";
import type { ExpressionError } from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";

export type CustomExpressionEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  /** The formula to edit; none for a new filter */
  clause: Lib.Expressionable | undefined;
  /** The top-level filter of the stage that holds the edited one, e.g. its OR group */
  ownerFilter: Lib.FilterClause | undefined;
  /** The query with the draft placed in the Bar, without changing the Bar */
  getDraftQuery: (
    query: Lib.Query,
    draft: FormulaDraft,
  ) => FormulaDraftQuery | ExpressionError;
  /** Places the filter in the Bar once */
  onApply: (clause: Lib.ExpressionClause) => void;
  onClose: ExternalEditorProps<Lib.FilterClause>["onClose"];
  onBack?: () => void;
  exitGuard: Ref<ExternalEditorExitGuard>;
};
