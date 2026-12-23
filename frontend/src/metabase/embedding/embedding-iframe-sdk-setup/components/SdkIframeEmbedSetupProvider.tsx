/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { type ReactNode, useMemo, useState } from "react";
import { useMount } from "react-use";

import { useSearchQuery } from "metabase/api";
import { trackEmbedWizardOpened } from "metabase/embedding/embedding-iframe-sdk-setup/analytics";
import { useEmbeddingParameters } from "metabase/embedding/embedding-iframe-sdk-setup/hooks/use-embedding-parameters";
import { useGuestEmbedUnsignedPreviewToken } from "metabase/embedding/embedding-iframe-sdk-setup/hooks/use-guest-embed-unsigned-preview-token";
import { useIsSsoEnabledAndConfigured } from "metabase/embedding/embedding-iframe-sdk-setup/hooks/use-is-sso-enabled-and-configured";
import { shouldAllowPreviewAndNavigation } from "metabase/embedding/embedding-iframe-sdk-setup/utils/should-allow-preview-and-navigation";
import type { SdkIframeEmbedSetupModalInitialState } from "metabase/embedding/types";
import { PLUGIN_EMBEDDING_IFRAME_SDK_SETUP } from "metabase/plugins";
import { useSetting } from "metabase/settings";

import { EMBED_STEPS } from "../constants";
import {
  SdkIframeEmbedSetupContext,
  type SdkIframeEmbedSetupContextType,
} from "../context";
import {
  useAvailableParameters,
  useGetCurrentResource,
  useParametersValues,
  useRecentItems,
  useSdkIframeEmbedNavigation,
} from "../hooks";
import { useSdkIframeEmbedSettings } from "../hooks/use-sdk-iframe-embed-settings";
import type { SdkIframeEmbedSetupStep } from "../types";
import { getExperienceFromSettings } from "../utils/get-default-sdk-iframe-embed-setting";
import { getResourceCustomVisualizations } from "../utils/get-resource-custom-visualizations";

interface SdkIframeEmbedSetupProviderProps {
  children: ReactNode;
  initialState: SdkIframeEmbedSetupModalInitialState | undefined;
  onClose: () => void;
}

export const SdkIframeEmbedSetupProvider = ({
  children,
  initialState,
  onClose,
}: SdkIframeEmbedSetupProviderProps) => {
  const isSimpleEmbedFeatureAvailable =
    PLUGIN_EMBEDDING_IFRAME_SDK_SETUP.isEnabled();

  // One setting backs both since 0.65.0; only the terms they gate still differ.
  const isModularEmbeddingEnabled = useSetting("enable-embedding-modular");
  const isSimpleEmbeddingEnabled = isModularEmbeddingEnabled;
  const isGuestEmbedsEnabled = isModularEmbeddingEnabled;

  const isSimpleEmbeddingTermsAccepted = !useSetting(
    "show-modular-embed-terms",
  );
  const isGuestEmbedsTermsAccepted = !useSetting("show-static-embed-terms");

  const isSsoEnabledAndConfigured = useIsSsoEnabledAndConfigured();

  useMount(() => {
    trackEmbedWizardOpened();
  });

  // We don't want to re-fetch the recent items every time we switch between
  // steps, therefore we load recent items once in the provider.
  const {
    recentDashboards,
    recentQuestions,
    recentCollections,
    addRecentItem,
    isRecentsLoading,
  } = useRecentItems();

  const { data: searchData } = useSearchQuery({
    limit: 0,
    models: ["dataset"],
    context: "embedding-setup",
  });

  const modelCount = searchData?.total ?? 0;

  const {
    settings,
    defaultSettings,
    isEmbedSettingsLoaded,
    replaceSettings,
    updateSettings,
  } = useSdkIframeEmbedSettings({
    initialState,
    recentDashboards,
    isRecentsLoading,
    modelCount,
    isSimpleEmbedFeatureAvailable,
    isGuestEmbedsEnabled,
    isSsoEnabledAndConfigured,
  });

  const defaultStep: SdkIframeEmbedSetupStep = useMemo(() => {
    if (initialState?.resourceType && initialState.resourceId) {
      // When the resource is already pre-selected, skip the experience step.
      // Dashboards and questions start at the options step, while data apps
      // have no options and start at the code step.
      const stepAfterExperience = EMBED_STEPS.find(
        (step) =>
          step.id !== "select-embed-experience" &&
          !step.excludedExperiences?.includes(defaultSettings.experience),
      );

      if (stepAfterExperience) {
        return stepAfterExperience.id;
      }
    }

    return "select-embed-experience";
  }, [initialState, defaultSettings.experience]);

  const [currentStep, setCurrentStep] =
    useState<SdkIframeEmbedSetupStep>(defaultStep);

  // Which embed experience are we setting up?
  const experience = useMemo(
    () => getExperienceFromSettings(settings),
    [settings],
  );

  const { resource, isError, isLoading, isFetching } = useGetCurrentResource({
    experience,
    dashboardId: settings.dashboardId,
    questionId: settings.questionId,
  });

  const embedSettings = useMemo(() => {
    const allowedCustomVisualizations =
      getResourceCustomVisualizations(resource);

    return {
      ...settings,
      // `settings` can still hold the allowlist of the previous item
      allowedCustomVisualizations:
        allowedCustomVisualizations.length > 0
          ? allowedCustomVisualizations
          : undefined,
    };
  }, [resource, settings]);

  const { availableParameters, initialAvailableParameters } =
    useAvailableParameters({
      experience,
      resource,
    });

  const {
    embeddingParameters,
    initialEmbeddingParameters,
    onEmbeddingParametersChange,
  } = useEmbeddingParameters({
    settings,
    updateSettings,
    resource,
    availableParameters,
    initialAvailableParameters,
  });

  const { parametersValuesById, previewParameterValuesBySlug } =
    useParametersValues({
      settings,
      availableParameters,
      embeddingParameters,
    });

  const guestEmbedUnsignedPreviewToken = useGuestEmbedUnsignedPreviewToken({
    settings,
    experience,
    previewParameterValuesBySlug,
    embeddingParameters,
  });

  const { handleNext, handleBack, canGoBack, isFirstStep, isLastStep } =
    useSdkIframeEmbedNavigation({
      isSimpleEmbedFeatureAvailable,
      isGuestEmbedsEnabled,
      isSsoEnabledAndConfigured,
      initialState,
      experience,
      resource,
      currentStep,
      defaultStep,
      setCurrentStep,
      settings,
      defaultSettings,
      embeddingParameters,
    });

  const isGuestEmbed = !!settings.isGuest;
  const allowPreviewAndNavigation = shouldAllowPreviewAndNavigation({
    isGuestEmbed,
    isGuestEmbedsEnabled,
    isGuestEmbedsTermsAccepted,
    isSimpleEmbedFeatureAvailable,
    isSimpleEmbeddingEnabled,
    isSimpleEmbeddingTermsAccepted,
  });

  const value: SdkIframeEmbedSetupContextType = {
    isSimpleEmbedFeatureAvailable,
    isSimpleEmbeddingEnabled,
    isSimpleEmbeddingTermsAccepted,
    isGuestEmbedsEnabled,
    isGuestEmbedsTermsAccepted,
    isSsoEnabledAndConfigured,
    currentStep,
    setCurrentStep,
    handleNext,
    handleBack,
    canGoBack,
    isFirstStep,
    isLastStep,
    initialState,
    allowPreviewAndNavigation,
    experience,
    resource,
    isError,
    isLoading,
    isFetching,
    isRecentsLoading,
    settings: embedSettings,
    defaultSettings,
    replaceSettings,
    updateSettings,
    recentDashboards,
    recentQuestions,
    recentCollections,
    addRecentItem,
    isEmbedSettingsLoaded,
    availableParameters,
    initialEmbeddingParameters,
    parametersValuesById,
    previewParameterValuesBySlug,
    embeddingParameters,
    onEmbeddingParametersChange,
    guestEmbedUnsignedPreviewToken,
    onClose,
  };

  return (
    <SdkIframeEmbedSetupContext.Provider value={value}>
      {children}
    </SdkIframeEmbedSetupContext.Provider>
  );
};
