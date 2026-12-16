import { useMemo, useState } from "react";
import { useDeepCompareEffect } from "react-use";

import type { SdkIframeEmbedSetupContextType } from "metabase/embedding/embedding-iframe-sdk-setup/context";
import { getResourceTypeFromExperience } from "metabase/embedding/embedding-iframe-sdk-setup/utils/get-resource-type-from-experience";
import { isQuestionOrDashboardSettings } from "metabase/embedding/embedding-iframe-sdk-setup/utils/is-question-or-dashboard-settings";
import { useSetting } from "metabase/settings";

import { getSignedToken } from "../../lib/auth/get-signed-token";
import { getUnsignedPreviewToken } from "../../lib/auth/get-unsigned-preview-token";

const SIGNED_TOKEN_FOR_SNIPPET_EXPIRATION_MINUTES = 10;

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
  const secretKey = useSetting("embedding-secret-key");

  const [signedTokenForSnippet, setSignedTokenForSnippet] = useState<
    string | null
  >(null);

  const isGuestEmbed = !!settings.isGuest;
  const isQuestionOrDashboard = isQuestionOrDashboardSettings(
    experience,
    settings,
  );

  useDeepCompareEffect(() => {
    if (!isGuestEmbed || !isQuestionOrDashboard || !secretKey) {
      return;
    }

    const generate = async () => {
      const resourceType = getResourceTypeFromExperience(experience);

      const signedTokenForSnippet = resourceType
        ? await getSignedToken(
            resourceType,
            settings.dashboardId ?? settings.questionId ?? "",
            previewParameterValuesBySlug,
            secretKey,
            embeddingParameters,
            SIGNED_TOKEN_FOR_SNIPPET_EXPIRATION_MINUTES,
          )
        : "";

      setSignedTokenForSnippet(signedTokenForSnippet);
    };

    generate();
  }, [
    isGuestEmbed,
    isQuestionOrDashboard,
    previewParameterValuesBySlug,
    experience,
    settings.dashboardId,
    settings.questionId,
    secretKey,
    embeddingParameters,
  ]);

  const unsignedPreviewToken = useMemo(() => {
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

  return { signedTokenForSnippet, unsignedPreviewToken };
};
