import { useMemo, useState } from "react";
import { ResizableBox } from "react-resizable";
import { match } from "ts-pattern";
import { t } from "ttag";
import "react-resizable/css/styles.css";
import noResultsSource from "assets/img/no_results.svg";
import { SdkIframeGuestEmbedStatusBar } from "metabase/embedding/embedding-iframe-sdk-setup/components/SdkIframeGuestEmbedStatusBar";
import { EMBED_STEPS } from "metabase/embedding/embedding-iframe-sdk-setup/constants";
import { isQuestionOrDashboardSettings } from "metabase/embedding/embedding-iframe-sdk-setup/utils/is-question-or-dashboard-settings";
import { isSiteUrlMatchingCurrentOrigin } from "metabase/embedding/embedding-iframe-sdk-setup/utils/is-site-url-matching-current-origin";
import type { SdkIframeEmbedSetupModalInitialState } from "metabase/embedding/types";
import { useSetting, useUpdateSettingsMutation } from "metabase/settings";
import {
  Box,
  Button,
  Card,
  Flex,
  Group,
  Icon,
  Image,
  Modal,
  Stack,
  Text,
} from "metabase/ui";
import type { SettingKey } from "metabase-types/api";

import { useSdkIframeEmbedSetupContext } from "../context";
import { useDataAppStatus } from "../data-apps/use-data-app-status";

import { EmbedPreviewLoadingOverlay } from "./EmbedPreviewLoadingOverlay";
import { SdkIframeEmbedPreview } from "./SdkIframeEmbedPreview";
import S from "./SdkIframeEmbedSetup.module.css";
import { SdkIframeEmbedSetupProvider } from "./SdkIframeEmbedSetupProvider";
import { SdkIframeEmbedSiteUrlMismatchError } from "./SdkIframeEmbedSiteUrlMismatchError";

export const SdkIframeEmbedSetupContent = () => {
  const [updateSettings] = useUpdateSettingsMutation();
  const {
    currentStep,
    handleNext,
    handleBack,
    canGoBack,
    allowPreviewAndNavigation,
    isSimpleEmbedFeatureAvailable,
    isLoading,
    isRecentsLoading,
    experience,
    resource,
    settings,
    onClose,
  } = useSdkIframeEmbedSetupContext();

  const StepContent = useMemo(
    () =>
      EMBED_STEPS.find((step) => step.id === currentStep)?.component ?? noop,
    [currentStep],
  );

  function handleEmbedDone() {
    // Setup guide: track step completion. The settings keep their embedding-hub names.
    // Test embed = guest or existing user session (for quick testing)
    // Production embed = full SSO setup
    const isTestEmbed = settings.isGuest || settings.useExistingUserSession;

    const settingKey: SettingKey = isTestEmbed
      ? "embedding-hub-test-embed-snippet-created"
      : "embedding-hub-production-embed-snippet-created";

    updateSettings({ [settingKey]: true });

    onClose();
  }

  const isQuestionOrDashboard = isQuestionOrDashboardSettings(
    experience,
    settings,
  );

  const { status: dataAppStatus, isDataAppMissing } =
    useDataAppStatus(settings);

  const isMissingResource =
    isDataAppMissing ||
    (isQuestionOrDashboard && !isLoading && (!resource || resource.archived));

  const isDefaultDashboardLoading =
    experience === "dashboard" && !settings.dashboardId && isRecentsLoading;

  // Admins can't fix the empty preview by selecting something when
  // modular embedding is off, or when a data app opens on the code step.
  const emptyPreviewMessage = match({
    needsModularEmbedding:
      !allowPreviewAndNavigation &&
      !settings.isGuest &&
      isSimpleEmbedFeatureAvailable,
    isDataAppOnCodeStep:
      experience === "data-app" && currentStep === "get-code",
    dataAppStatus,
  })
    .with(
      { needsModularEmbedding: true },
      () => t`Preview will appear when you enable modular embedding`,
    )
    .with({ isDataAppOnCodeStep: true, dataAppStatus: "loading" }, () => null)
    .with(
      { isDataAppOnCodeStep: true, dataAppStatus: "unavailable" },
      () => t`This data app can't be previewed.`,
    )
    .otherwise(() => t`Preview will appear when you select what to embed`);

  const siteUrl = useSetting("site-url");
  const isSiteUrlMismatched = !isSiteUrlMatchingCurrentOrigin(siteUrl);

  const nextStepButton = match(currentStep)
    .with("get-code", () => (
      <Button
        variant="filled"
        disabled={
          !allowPreviewAndNavigation ||
          isMissingResource ||
          resource?.enable_embedding === false
        }
        onClick={handleEmbedDone}
        leftSection={<Icon name="check_filled" />}
      >
        {t`Done`}
      </Button>
    ))
    .with("select-embed-options", () => (
      <Button
        variant="filled"
        disabled={!allowPreviewAndNavigation || isMissingResource}
        onClick={handleNext}
      >
        {t`Get code`}
      </Button>
    ))
    .otherwise(() => (
      <Button
        variant="filled"
        onClick={handleNext}
        disabled={!allowPreviewAndNavigation || isMissingResource}
      >
        {experience === "data-app" ? t`Get code` : t`Next`}
      </Button>
    ));

  return (
    <Box
      className={S.Container}
      data-testid="sdk-iframe-embed-setup-modal-content"
    >
      <SidebarResizer>
        <Box className={S.Sidebar} component="aside">
          <Stack className={S.SidebarContent} gap="lg">
            <Stack gap="lg" flex={1}>
              <StepContent />
            </Stack>
          </Stack>

          <Group className={S.Navigation} justify="space-between">
            {canGoBack && (
              <Button
                onClick={handleBack}
                disabled={!allowPreviewAndNavigation}
              >
                {t`Back`}
              </Button>
            )}

            <Box ml="auto">{nextStepButton}</Box>
          </Group>
        </Box>
      </SidebarResizer>

      <Box className={S.PreviewPanel}>
        <Stack h="100%">
          <Modal.CloseButton />

          <SdkIframeGuestEmbedStatusBar />

          {allowPreviewAndNavigation && !isMissingResource ? (
            isSiteUrlMismatched ? (
              <SdkIframeEmbedSiteUrlMismatchError siteUrl={siteUrl} />
            ) : isDefaultDashboardLoading ? (
              <Card h="100%" pos="relative">
                <EmbedPreviewLoadingOverlay isVisible />
              </Card>
            ) : (
              <SdkIframeEmbedPreview />
            )
          ) : (
            <Card h="100%">
              <Flex h="100%" align="center" justify="center">
                <Stack align="center" gap="lg">
                  <Image
                    w={120}
                    h={120}
                    src={noResultsSource}
                    alt="No results"
                  />
                  {emptyPreviewMessage && (
                    <Text c="text-secondary" ta="center" maw="24rem">
                      {emptyPreviewMessage}
                    </Text>
                  )}
                </Stack>
              </Flex>
            </Card>
          )}
        </Stack>
      </Box>
    </Box>
  );
};

const SidebarResizer = ({ children }: { children: React.ReactNode }) => {
  const [sidebarWidth, setSidebarWidth] = useState(400);

  return (
    <ResizableBox
      width={sidebarWidth}
      height={Infinity}
      minConstraints={[300, Infinity]}
      maxConstraints={[600, Infinity]}
      onResizeStop={(_, data) => setSidebarWidth(data.size.width)}
      axis="x"
      handle={<div className={S.ResizeHandle} />}
    >
      {children}
    </ResizableBox>
  );
};

type SdkIframeEmbedSetupModalProps = {
  opened: boolean;
  onClose: () => void;
  initialState?: SdkIframeEmbedSetupModalInitialState;
};

export const SdkIframeEmbedSetupModal = ({
  opened,
  onClose,
  initialState,
}: SdkIframeEmbedSetupModalProps) => (
  <Modal
    opened={opened}
    fullScreen
    withCloseButton={false}
    transitionProps={{ transition: "fade", duration: 200 }}
    onClose={onClose}
  >
    <Modal.Content style={{ overflow: "hidden" }}>
      <SdkIframeEmbedSetupProvider
        initialState={initialState}
        onClose={onClose}
      >
        <SdkIframeEmbedSetupContent />
      </SdkIframeEmbedSetupProvider>
    </Modal.Content>
  </Modal>
);

const noop = () => null;
