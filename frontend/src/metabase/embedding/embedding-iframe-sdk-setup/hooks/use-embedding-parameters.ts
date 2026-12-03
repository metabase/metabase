import { useCallback, useEffect, useMemo, useRef } from "react";

import { getDefaultEmbeddingParams } from "metabase/embedding/components/EmbedModal/StaticEmbedSetupPane/lib/get-default-embedding-params";
import type { SdkIframeEmbedSetupContextType } from "metabase/embedding/embedding-iframe-sdk-setup/context";
import { useEmbeddingParametersConversion } from "metabase/embedding/embedding-iframe-sdk-setup/hooks/use-embedding-parameters-conversion";
import type {
  Card,
  Dashboard,
  EmbeddingParameters,
  Parameter,
} from "metabase-types/api";

export const useEmbeddingParameters = ({
  settings,
  updateSettings,
  resource,
  initialAvailableParameters,
  availableParameters,
}: Pick<SdkIframeEmbedSetupContextType, "settings" | "updateSettings"> & {
  resource: Dashboard | Card | null;
  initialAvailableParameters: Parameter[] | null;
  availableParameters: Parameter[];
}) => {
  const { convertToEmbedSettings, convertToEmbeddingParameters } =
    useEmbeddingParametersConversion();

  const resourceKey = resource
    ? `${"dashcards" in resource ? "dashboard" : "card"}:${resource.id}`
    : null;
  const initializationRef = useRef<{ key: string | null; done: boolean }>({
    key: null,
    done: false,
  });

  const areEmbeddingParametersInitialized =
    (!!settings.dashboardId || !!settings.questionId) &&
    (("hiddenParameters" in settings && !!settings.hiddenParameters) ||
      ("lockedParameters" in settings && !!settings.lockedParameters));

  const initialEmbeddingParameters = useMemo(() => {
    if (!resource || !initialAvailableParameters) {
      return null;
    }

    return getDefaultEmbeddingParams(resource, initialAvailableParameters);
  }, [initialAvailableParameters, resource]);

  const embeddingParameters = useMemo(() => {
    const hiddenParameters =
      "hiddenParameters" in settings ? settings.hiddenParameters : undefined;
    const lockedParameters =
      "lockedParameters" in settings ? settings.lockedParameters : undefined;

    return convertToEmbeddingParameters(
      availableParameters,
      hiddenParameters,
      lockedParameters,
    );
  }, [availableParameters, convertToEmbeddingParameters, settings]);

  const onEmbeddingParametersChange = useCallback(
    (embeddingParameters: EmbeddingParameters) => {
      updateSettings(convertToEmbedSettings(embeddingParameters));
    },
    [convertToEmbedSettings, updateSettings],
  );

  useEffect(() => {
    if (initializationRef.current.key !== resourceKey) {
      initializationRef.current = { key: resourceKey, done: false };
    }
    if (
      resourceKey !== null &&
      !initializationRef.current.done &&
      settings.isGuest &&
      initialEmbeddingParameters !== null
    ) {
      initializationRef.current.done = true;
      onEmbeddingParametersChange(initialEmbeddingParameters);
    }
  }, [
    initialEmbeddingParameters,
    onEmbeddingParametersChange,
    settings.isGuest,
    resourceKey,
  ]);

  return {
    areEmbeddingParametersInitialized,
    initialEmbeddingParameters,
    embeddingParameters,
    onEmbeddingParametersChange,
  };
};
