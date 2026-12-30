import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { useListDatabasesQuery } from "metabase/api";
import { QuestionPickerModal } from "metabase/common/components/Pickers";
import { UpsellGem } from "metabase/common/components/upsells/components/UpsellGem";
import { useHasTokenFeature } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import {
  canCreateTransformCollections,
  canCreateTransforms,
  getShouldShowPythonTransformsUpsell,
} from "metabase/transforms/selectors";
import { Box, Button, Center, Icon, Loader, Menu, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

import { trackTransformCreate } from "../../../analytics";
import { CreateTransformCollectionModal } from "../../../components/CreateTransformCollectionModal";

import { shouldDisableItem } from "./utils";

export const CreateTransformMenu = () => {
  const navigate = useNavigate();
  const [isPickerOpened, { open: openPicker, close: closePicker }] =
    useDisclosure();
  const [
    isCollectionModalOpened,
    { open: openCollectionModal, close: closeCollectionModal },
  ] = useDisclosure();

  const hasPythonTransformsFeature = useHasTokenFeature("transforms-python");
  const shouldShowPythonTransformsUpsell = useSelector(
    getShouldShowPythonTransformsUpsell,
  );

  const { data: databases, isLoading } = useListDatabasesQuery({
    include_analytics: true,
  });
  const shouldShowPythonScriptOption =
    hasPythonTransformsFeature || shouldShowPythonTransformsUpsell;
  const canCreate = useSelector(canCreateTransforms);
  const canCreateCollections = useSelector(canCreateTransformCollections);
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  const handlePythonClick = () => {
    navigate(Urls.newPythonTransform()); // Route will show upsell modal if feature is not enabled

    if (hasPythonTransformsFeature) {
      trackTransformCreate({ creationType: "python" });
    }
  };

  if (!canCreate && !canCreateCollections) {
    return (
      <Tooltip
        label={
          isRemoteSyncReadOnly
            ? t`Transforms can't be created while synced content is read-only here`
            : t`You don't have permission to create transforms`
        }
      >
        <Button
          aria-label={t`Create a transform`}
          disabled
          leftSection={<Icon name="add" size={16} />}
        >
          {t`New`}
        </Button>
      </Tooltip>
    );
  }

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <Tooltip label={t`Create a transform`}>
            <Button
              aria-label={t`Create a transform`}
              leftSection={<Icon name="add" size={16} />}
            >
              {t`New`}
            </Button>
          </Tooltip>
        </Menu.Target>
        <Menu.Dropdown>
          {isLoading ? (
            <Center>
              <Loader size="sm" />
            </Center>
          ) : (
            <>
              <Menu.Label>{t`Create your transform with…`}</Menu.Label>
              <Tooltip
                label={t`You don't have permission to create transforms`}
                disabled={canCreate}
              >
                <Box>
                  <Menu.Item
                    leftSection={<Icon name="notebook" />}
                    disabled={!canCreate}
                    onClick={() => {
                      trackTransformCreate({ creationType: "query" });
                      navigate(Urls.newQueryTransform());
                    }}
                  >
                    {t`Query builder`}
                  </Menu.Item>
                  <Menu.Item
                    leftSection={<Icon name="sql" />}
                    disabled={!canCreate}
                    onClick={() => {
                      trackTransformCreate({ creationType: "native" });
                      navigate(Urls.newNativeTransform());
                    }}
                  >
                    {t`SQL query`}
                  </Menu.Item>

                  {shouldShowPythonScriptOption && (
                    <Menu.Item
                      leftSection={<Icon name="code_block" />}
                      rightSection={
                        !hasPythonTransformsFeature ? (
                          <UpsellGem size={14} />
                        ) : null
                      }
                      disabled={!canCreate}
                      onClick={handlePythonClick}
                    >
                      {t`Python script`}
                    </Menu.Item>
                  )}
                  <Menu.Item
                    leftSection={<Icon name="insight" />}
                    disabled={!canCreate}
                    onClick={() => {
                      trackTransformCreate({ creationType: "saved-question" });
                      openPicker();
                    }}
                  >
                    {t`Copy of a saved question`}
                  </Menu.Item>
                </Box>
              </Tooltip>
              <Menu.Divider />
              <Menu.Item
                leftSection={<Icon name="folder" />}
                disabled={!canCreateCollections}
                onClick={openCollectionModal}
              >
                {t`Transform folder`}
              </Menu.Item>
            </>
          )}
        </Menu.Dropdown>
      </Menu>

      {isPickerOpened && (
        <QuestionPickerModal
          title={t`Pick a question or a model`}
          models={["card", "dataset"]}
          isDisabledItem={(item) => shouldDisableItem(item, databases?.data)}
          onChange={(item) => {
            navigate(
              Urls.newTransformFromCard({ id: item.id, name: item.name }),
            );
            closePicker();
          }}
          onClose={closePicker}
        />
      )}

      {isCollectionModalOpened && (
        <CreateTransformCollectionModal onClose={closeCollectionModal} />
      )}
    </>
  );
};
