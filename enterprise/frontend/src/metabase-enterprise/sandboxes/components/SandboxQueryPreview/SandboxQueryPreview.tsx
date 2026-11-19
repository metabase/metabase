import { useMemo, useState } from "react";
import { t } from "ttag";

import { useGetNativeDatasetQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useMetadataProvider } from "metabase/metadata-store";
import { QueryEditorWithParameters } from "metabase/parameters/components/QueryEditorWithParameters";
import {
  type QueryEditorUiOptions,
  getInitialUiState,
} from "metabase/querying/editor/components/QueryEditor";
import { Alert, Box, Code, Icon, Loader } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { DatabaseId, DatasetQuery } from "metabase-types/api";

import { isEditableSandboxQuery } from "../../utils";

import S from "./SandboxQueryPreview.module.css";

const UI_OPTIONS: QueryEditorUiOptions = {
  readOnly: true,
  hidePreview: true,
  canChangeDatabase: false,
  shouldShowLibrary: false,
};

type SandboxQueryPreviewProps = {
  databaseId: DatabaseId;
  query: DatasetQuery;
};

export function SandboxQueryPreview({
  databaseId,
  query,
}: SandboxQueryPreviewProps) {
  const metadataProvider = useMetadataProvider(databaseId);
  const [uiState, setUiState] = useState(getInitialUiState);
  const libQuery = useMemo(
    () => Lib.fromJsQuery(metadataProvider, query),
    [metadataProvider, query],
  );

  if (!isEditableSandboxQuery(libQuery)) {
    return <CompiledSandboxQuery query={query} />;
  }

  if (Lib.queryDisplayInfo(libQuery).isNative) {
    return (
      <Code block className={S.sql} data-testid="sandbox-query-sql">
        {Lib.rawNativeQuery(libQuery)}
      </Code>
    );
  }

  return (
    <Box className={S.notebook} data-testid="sandbox-query-notebook">
      <QueryEditorWithParameters
        query={libQuery}
        uiState={uiState}
        uiOptions={UI_OPTIONS}
        onChangeQuery={() => undefined}
        onChangeUiState={setUiState}
      />
    </Box>
  );
}

// Sent as stored: Lib.toJsQuery would drop the native stages' columns, which a join needs to compile.
function CompiledSandboxQuery({ query }: { query: DatasetQuery }) {
  const { data, error, isFetching } = useGetNativeDatasetQuery(query);

  if (isFetching) {
    return <Loader />;
  }

  if (error != null || data == null) {
    return (
      <Alert color="error" icon={<Icon name="warning" />}>
        {getErrorMessage(error, t`This query can’t be shown as SQL.`)}
      </Alert>
    );
  }

  return (
    <Code block className={S.sql} data-testid="sandbox-query-compiled-sql">
      {data.query}
    </Code>
  );
}
