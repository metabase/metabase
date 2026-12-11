import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { useGetNativeDatasetQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { CodeEditor } from "metabase/common/components/CodeEditor";
import { CopyButton } from "metabase/common/components/CopyButton";
import {
  formatNativeQuery,
  getEngineNativeType,
} from "metabase/databases/utils/engine";
import {
  ActionIcon,
  Alert,
  Box,
  Center,
  Group,
  Icon,
  Loader,
  Modal,
  Tooltip,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  VisualizationSettings,
} from "metabase-types/api";

import { canWriteNativeQuery } from "../native-question";

import { OpenNativeQuestionButton } from "./OpenNativeQuestionButton";
import S from "./ViewSqlButton.module.css";

type ViewSqlButtonProps = {
  query: Lib.Query;
  display: CardDisplayType;
  vizSettings: VisualizationSettings;
};

/**
 * Shows the native query an analysis runs, to anyone who can write one, and
 * opens it as a question.
 */
export const ViewSqlButton = ({
  query,
  display,
  vizSettings,
}: ViewSqlButtonProps) => {
  const [isOpened, { open, close }] = useDisclosure(false);
  if (!canWriteNativeQuery(query)) {
    return null;
  }
  const label = t`View the SQL`;
  return (
    <>
      <Tooltip label={label}>
        <ActionIcon variant="subtle" aria-label={label} onClick={open}>
          <Icon name="sql" />
        </ActionIcon>
      </Tooltip>
      {isOpened && (
        <SqlModal
          query={query}
          display={display}
          vizSettings={vizSettings}
          onClose={close}
        />
      )}
    </>
  );
};

type SqlModalProps = {
  query: Lib.Query;
  display: CardDisplayType;
  vizSettings: VisualizationSettings;
  onClose: () => void;
};

const SqlModal = ({ query, display, vizSettings, onClose }: SqlModalProps) => {
  const engine = Lib.databaseDisplayInfo(query)?.engine ?? undefined;
  const { data, error, isFetching } = useGetNativeDatasetQuery(
    Lib.toJsQuery(query),
  );
  const nativeQuery =
    data !== undefined ? formatNativeQuery(data.query) : undefined;

  return (
    <Modal title={t`SQL for this analysis`} size="xl" opened onClose={onClose}>
      {/* A fixed height, so the modal doesn't grow when the SQL loads. */}
      <Box h="60vh" className={S.content}>
        {isFetching && (
          <Center h="100%">
            <Loader />
          </Center>
        )}
        {!isFetching && error !== undefined && (
          <Alert color="error" icon={<Icon name="warning" />}>
            {getErrorMessage(error)}
          </Alert>
        )}
        {!isFetching && nativeQuery !== undefined && (
          <Box pos="relative">
            <CodeEditor
              value={nativeQuery}
              language={getEngineNativeType(engine)}
              readOnly
            />
            <Box p="sm" pos="absolute" right={0} top={0}>
              <CopyButton value={nativeQuery} />
            </Box>
          </Box>
        )}
      </Box>
      <Group justify="flex-end" mt="lg">
        <OpenNativeQuestionButton
          query={query}
          display={display}
          vizSettings={vizSettings}
        />
      </Group>
    </Modal>
  );
};
