import { useMemo } from "react";

import type { SdkIframeEmbedSetupContextType } from "metabase/embedding/embedding-iframe-sdk-setup/context";
import { getResourceTypeFromExperience } from "metabase/embedding/embedding-iframe-sdk-setup/utils/get-resource-type-from-experience";
import { isQuestionOrDashboardSettings } from "metabase/embedding/embedding-iframe-sdk-setup/utils/is-question-or-dashboard-settings";

import { getPreviewToken } from "../../lib/auth/get-preview-token";

export const useGetGuestEmbedSignedToken = ({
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

  const resourceType = getResourceTypeFromExperience(experience);
  const signedTokenForSnippet =
    isGuestEmbed && isQuestionOrDashboard ? "YOUR_SIGNED_EMBED_TOKEN" : null;
  const previewToken = useMemo(
    () =>
      isGuestEmbed && isQuestionOrDashboard && resourceType
        ? getPreviewToken(
            resourceType,
            settings.dashboardId ?? settings.questionId ?? "",
            previewParameterValuesBySlug,
            embeddingParameters,
          )
        : null,
    [
      isGuestEmbed,
      isQuestionOrDashboard,
      resourceType,
      settings.dashboardId,
      settings.questionId,
      previewParameterValuesBySlug,
      embeddingParameters,
    ],
  );

  return { signedTokenForSnippet, previewToken };
};
