import { useEffect } from "react";
import { t } from "ttag";

import type { UpsellAction } from "metabase/common/components/upsells/components/UpsellCta";
import { useStoreUrl, useToast } from "metabase/common/hooks";
import {
  type UpsellFlowOpts,
  useDefaultUpsellFlow,
} from "metabase/common/hooks/use-upgrade-url/use-upgrade-url";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { withUserDetails, withUtmParams } from "metabase/selectors/settings";
import {
  getPlan,
  useSetting,
  useUpdateSettingMutation,
} from "metabase/settings";
import { reload } from "metabase/utils/dom";
import {
  LICENSE_ACCEPTED_URL_HASH,
  getTokenUpdateError,
  markLicenseActivated,
} from "metabase-enterprise/settings/hooks/use-license";

const NOTIFICATION_TIMEOUT = 30_000;
const METABASE_INSTANCE_WINDOW_NAME = "metabase-instance";

/**
 * Admins of unlicensed self-hosted instances open the Store in a new tab, activate the
 * license token the Store posts back, and report the result to the Store.
 * Everyone else gets the default call to action. Upsells the Pro self-hosted
 * checkout doesn't sell call `useDefaultUpsellFlow` directly.
 */
export function useUpsellFlow(opts: UpsellFlowOpts): UpsellAction {
  const defaultFlow = useDefaultUpsellFlow(opts);
  const storeTabFlow = useStoreTabUpsellFlow(opts);
  const plan = getPlan(useSetting("token-features"));
  const isAdmin = useSelector(getUserIsAdmin);
  // Only admins can save the token the Store sends back; hosted is never "oss"
  const canActivateLicense = isAdmin && plan === "oss";
  return canActivateLicense ? storeTabFlow : defaultFlow;
}

function useStoreTabUpsellFlow({
  campaign,
  location,
}: UpsellFlowOpts): UpsellAction {
  const [sendToast] = useToast();
  const [updateSetting] = useUpdateSettingMutation();
  const storeUrl = useStoreUrl(
    "checkout/upgrade/self-hosted",
    withUserDetails,
    withUtmParams({ campaign, location }),
  );

  // The first mounted CTA strips the hash, so the toast shows once per reload
  useEffect(() => {
    if (window.location.hash === LICENSE_ACCEPTED_URL_HASH) {
      history.pushState("", document.title, window.location.pathname);
      sendToast({
        message: t`License activated successfully`,
        icon: "check_filled",
        timeout: NOTIFICATION_TIMEOUT,
      });
    }
  }, [sendToast]);

  async function activateToken(
    token: string,
    storeWindow: WindowProxy,
    storeOrigin: string,
  ) {
    try {
      await updateSetting({
        key: "premium-embedding-token",
        value: token,
      }).unwrap();
    } catch (error) {
      sendToast({
        variant: "negative",
        message: getTokenUpdateError(error),
        timeout: NOTIFICATION_TIMEOUT,
      });
      sendMessageTokenActivation(false, storeWindow, storeOrigin);
      return;
    }
    sendMessageTokenActivation(true, storeWindow, storeOrigin);
    // Features apply only after a full reload
    markLicenseActivated();
    reload();
  }

  function openStoreTab() {
    const url = new URL(storeUrl);
    url.searchParams.set("return_url", window.location.href);
    const storeWindow = window.open(url.toString(), "_blank");
    if (!storeWindow) {
      return;
    }
    listenToStore({
      storeOrigin: url.origin,
      activate: (token) => void activateToken(token, storeWindow, url.origin),
    });
  }

  return { kind: "callback", onClick: openStoreTab };
}

interface StoreListener {
  storeOrigin: string;
  activate: (token: string) => void;
}

// One listener per window, kept after the clicked CTA unmounts; the latest click wins.
let activeStoreListener: StoreListener | null = null;
let originalWindowName = "";

function handleStoreMessage(event: MessageEvent<LicenseTokenMessage>) {
  if (!activeStoreListener) {
    return;
  }
  const token = handleMessageFromStore(event, activeStoreListener.storeOrigin);
  if (token) {
    const { activate } = activeStoreListener;
    stopListeningToStore();
    activate(token);
  }
}

function listenToStore(listener: StoreListener) {
  if (!activeStoreListener) {
    originalWindowName = window.name;
    // Setting window name allows Store to move the focus back to the named window
    window.name = METABASE_INSTANCE_WINDOW_NAME;
    window.addEventListener("message", handleStoreMessage);
  }
  activeStoreListener = listener;
}

export function stopListeningToStore() {
  if (!activeStoreListener) {
    return;
  }
  activeStoreListener = null;
  window.name = originalWindowName;
  window.removeEventListener("message", handleStoreMessage);
}

interface LicenseTokenActivationMessage {
  source: "metabase-instance";
  type: "license-token-activated";
  payload: {
    success: boolean;
  };
}

interface LicenseTokenMessage {
  source: "metabase-store";
  type: "license-token-created";
  payload: {
    licenseToken: string;
  };
}

function handleMessageFromStore(
  event: MessageEvent<LicenseTokenMessage>,
  storeOrigin: string,
) {
  if (event.origin !== storeOrigin) {
    return;
  }

  if (event.data.source !== "metabase-store") {
    return;
  }

  if (event.data.type === "license-token-created") {
    return event.data.payload.licenseToken;
  }
}

function sendMessageTokenActivation(
  success: boolean,
  storeWindow: WindowProxy,
  storeOrigin: string,
) {
  storeWindow.postMessage(
    {
      source: "metabase-instance",
      type: "license-token-activated",
      payload: {
        success,
      },
    } satisfies LicenseTokenActivationMessage,
    storeOrigin,
  );
}
