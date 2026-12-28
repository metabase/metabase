import { t } from "ttag";

import { ViewOnlyBadge } from "metabase/common/components/ViewOnlyBadge";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { useHiddenSourceTables } from "./hooks";

export function ViewOnlyTag({ question }: { question: Question }) {
  const { isEditable } = Lib.queryDisplayInfo(question.query());
  const hiddenSourceTables = useHiddenSourceTables(question);

  if (isEditable) {
    return null;
  }

  const tableName = hiddenSourceTables[0]?.displayName;

  return (
    <ViewOnlyBadge
      mt={4}
      message={
        tableName
          ? t`One of the administrators hid the source table “${tableName}”, making this question view-only.`
          : undefined
      }
    />
  );
}
