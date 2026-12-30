import { useMemo } from "react";

import type { SdkIframeEmbedSetupContextType } from "metabase/embedding/embedding-iframe-sdk-setup/context";
import { getResourceTypeFromExperience } from "metabase/embedding/embedding-iframe-sdk-setup/utils/get-resource-type-from-experience";
import { isQuestionOrDashboardSettings } from "metabase/embedding/embedding-iframe-sdk-setup/utils/is-question-or-dashboard-settings";

import { getUnsignedPreviewToken } from "../../lib/auth/get-unsigned-preview-token";

export const useGuestEmbedUnsignedPreviewToken = ({
  settings,
  experience,
  previewParameterValuesBySlug,
  embeddingParameters,
}: Pick<
  SdkIframeEmbedSetupContextType,
  | "settings"
  | "experience"
  | "previewParameterValuesBySlug"
  | "embeddingParameters"
>) => {
  const isGuestEmbed = !!settings.isGuest;
  const isQuestionOrDashboard = isQuestionOrDashboardSettings(
    experience,
    settings,
  );

  return useMemo(() => {
    const resourceType = getResourceTypeFromExperience(experience);

    return isGuestEmbed && isQuestionOrDashboard && resourceType
      ? getUnsignedPreviewToken(
          resourceType,
          settings.dashboardId ?? settings.questionId ?? "",
          previewParameterValuesBySlug,
          embeddingParameters,
        )
      : null;
  }, [
    isGuestEmbed,
    isQuestionOrDashboard,
    experience,
    settings.dashboardId,
    settings.questionId,
    previewParameterValuesBySlug,
    embeddingParameters,
  ]);
};
