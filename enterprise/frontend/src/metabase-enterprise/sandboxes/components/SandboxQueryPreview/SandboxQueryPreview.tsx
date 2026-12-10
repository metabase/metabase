import { useMemo, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import {
  CardMetadataOverridesContext,
  useMetadataProvider,
} from "metabase/metadata-store";
import { QueryEditorWithParameters } from "metabase/parameters/components/QueryEditorWithParameters";
import {
  type QueryEditorUiOptions,
  getInitialUiState,
} from "metabase/querying/editor/components/QueryEditor";
import { Alert, Box, Icon, Loader } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { CardId, DatabaseId, DatasetQuery } from "metabase-types/api";

import { useShownSandboxQuery } from "../../hooks/use-shown-sandbox-query";

import S from "./SandboxQueryPreview.module.css";

const UI_OPTIONS: QueryEditorUiOptions = {
  cardType: "question",
  cardDisplay: "table",
  readOnly: true,
  canChangeDatabase: false,
  shouldShowLibrary: false,
  hideSnippets: true,
  hidePreview: true,
  hidePreviewQueryButton: true,
};

type SandboxQueryPreviewProps = {
  databaseId: DatabaseId;
  query: DatasetQuery;
  /** The snapshots of the sandbox. `query` shows each under its original's id and with its frozen columns. */
  snapshotIds: CardId[];
};

export function SandboxQueryPreview({
  databaseId,
  query: storedQuery,
  snapshotIds,
}: SandboxQueryPreviewProps) {
  const shown = useShownSandboxQuery(storedQuery, snapshotIds);

  return (
    <Box className={S.preview} data-testid="sandbox-query-preview">
      {shown.query != null ? (
        <CardMetadataOverridesContext.Provider value={shown.cards}>
          <ShownQuery databaseId={databaseId} query={shown.query} />
        </CardMetadataOverridesContext.Provider>
      ) : shown.error != null ? (
        <Alert color="error" icon={<Icon name="warning" />}>
          {getErrorMessage(shown.error, t`This query can’t be shown.`)}
        </Alert>
      ) : (
        <Loader data-testid="sandbox-query-preview-loading" />
      )}
    </Box>
  );
}

function ShownQuery({
  databaseId,
  query,
}: {
  databaseId: DatabaseId;
  query: DatasetQuery;
}) {
  const metadataProvider = useMetadataProvider(databaseId);
  const [uiState, setUiState] = useState(getInitialUiState);
  const libQuery = useMemo(
    () => Lib.fromJsQuery(metadataProvider, query),
    [metadataProvider, query],
  );

  return (
    <QueryEditorWithParameters
      query={libQuery}
      uiState={uiState}
      uiOptions={UI_OPTIONS}
      parametersAreUserVisible={false}
      onChangeQuery={() => undefined}
      onChangeUiState={setUiState}
    />
  );
}
