import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import { useToast } from "metabase/common/hooks/use-toast";
import { useSelector } from "metabase/redux";
import { getIsWhiteLabeling } from "metabase/selectors/whitelabel";
import {
  useGetVersionInfoQuery,
  useSetting,
  useUpdateSettingMutation,
} from "metabase/settings";
import { isWithinIframe } from "metabase/utils/iframe";

import { getLatestEligibleReleaseNotes } from "./utils";

export function useWhatsNewNotification() {
  const isEmbeddingIframe = isWithinIframe();
  const isWhiteLabeling = useSelector(getIsWhiteLabeling);
  const currentVersion = useSetting("version");
  const lastAcknowledgedVersion = useSetting("last-acknowledged-version");
  const [updateSetting] = useUpdateSettingMutation();
  const [sendToast] = useToast();
  const { data: versionInfo } = useGetVersionInfoQuery(undefined, {
    skip: isEmbeddingIframe || isWhiteLabeling,
  });
  const releaseNotesUrl = getLatestEligibleReleaseNotes({
    versionInfo,
    currentVersion: currentVersion.tag,
    lastAcknowledgedVersion,
    isEmbeddingIframe,
    isWhiteLabeling,
  })?.announcement_url;

  const handleDismiss = async () => {
    try {
      await updateSetting({
        key: "last-acknowledged-version",
        value: currentVersion.tag,
      }).unwrap();
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Unable to dismiss the notification`),
        variant: "negative",
      });
    }
  };

  return { releaseNotesUrl, handleDismiss };
}
