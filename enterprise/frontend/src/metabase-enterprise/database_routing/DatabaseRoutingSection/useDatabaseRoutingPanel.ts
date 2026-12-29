import { useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import { useToast } from "metabase/common/hooks/use-toast";
import { hasDbRoutingEnabled } from "metabase/common/utils/database";
import { useUpdateRouterDatabaseMutation } from "metabase-enterprise/api";
import type { Database, DatabaseAnonymousReach } from "metabase-types/api";

import type { AnonymousAccessQuestion } from "../AnonymousAccessChoiceModal";
import type { PanelReachFraming } from "../AnonymousReachList";

export const useDatabaseRoutingPanel = (
  database: Database,
  anonymousReach: DatabaseAnonymousReach | undefined,
) => {
  const [sendToast] = useToast();
  const [updateRouterDatabase] = useUpdateRouterDatabaseMutation();

  const anonymouslyReachable = (anonymousReach?.total ?? 0) > 0;

  const userAttribute = database.router_user_attribute ?? undefined;
  const isRoutingStored = hasDbRoutingEnabled(database);

  const [tempEnabled, setTempEnabled] = useState(false);
  const enabled = tempEnabled || isRoutingStored;

  const [pendingAnonymousAccess, setPendingAnonymousAccess] = useState<
    boolean | undefined
  >(undefined);
  const [attributeAwaitingAnswer, setAttributeAwaitingAnswer] = useState<
    string | undefined
  >(undefined);
  const [isConfirmingRevoke, setIsConfirmingRevoke] = useState(false);

  const pendingGrant = isRoutingStored ? undefined : pendingAnonymousAccess;
  const anonymousAccessGranted =
    pendingGrant ?? !!database.router_anonymous_access_granted;
  const canChangeAnonymousAccess =
    isRoutingStored || pendingGrant !== undefined;

  const hasStoppedServingAnonymousVisitors =
    isRoutingStored && !anonymousAccessGranted && anonymouslyReachable;

  const mustAnswerBeforeStoring =
    !isRoutingStored && anonymouslyReachable && pendingGrant === undefined;
  const isChoosingGrant =
    mustAnswerBeforeStoring &&
    (tempEnabled || attributeAwaitingAnswer !== undefined);

  const getPanelReachFraming = (): PanelReachFraming | null => {
    if (!enabled || !anonymouslyReachable) {
      return null;
    }
    if (anonymousAccessGranted) {
      return "keeps-working";
    }
    if (isRoutingStored) {
      return "has-stopped";
    }
    return pendingGrant === false ? "would-stop" : null;
  };

  const getOpenQuestion = (): AnonymousAccessQuestion | null => {
    if (isConfirmingRevoke) {
      return "revoke";
    }
    return isChoosingGrant ? "choose" : null;
  };

  const sendFailureToast = (error: unknown) =>
    sendToast({ message: getErrorMessage(error), variant: "negative" });

  const storeRouter = async (
    attribute: string,
    granted: boolean | undefined,
  ) => {
    const result = await updateRouterDatabase({
      id: database.id,
      user_attribute: attribute,
      // An omitted grant leaves the stored one alone.
      ...(granted !== undefined && { anonymous_access_granted: granted }),
    });
    // resolves, not rejects, on failure
    if ("error" in result) {
      sendFailureToast(result.error);
      return;
    }
    sendToast({
      message: isRoutingStored
        ? t`Database routing updated`
        : t`Database routing enabled`,
    });
  };

  const chooseUserAttribute = async (attribute: string) => {
    if (mustAnswerBeforeStoring) {
      setAttributeAwaitingAnswer(attribute);
      return;
    }
    await storeRouter(attribute, pendingGrant);
  };

  const writeAnonymousAccess = async (attribute: string, granted: boolean) => {
    const result = await updateRouterDatabase({
      id: database.id,
      user_attribute: attribute,
      anonymous_access_granted: granted,
    });
    if ("error" in result) {
      sendFailureToast(result.error);
      return;
    }
    sendToast({
      message: granted
        ? t`Anonymous access allowed`
        : t`Anonymous access disallowed`,
    });
  };

  const changeAnonymousAccess = async (granted: boolean) => {
    if (!userAttribute) {
      setPendingAnonymousAccess(granted);
      return;
    }
    if (!granted && anonymouslyReachable) {
      setIsConfirmingRevoke(true);
      return;
    }
    await writeAnonymousAccess(userAttribute, granted);
  };

  const discardPendingRouting = () => {
    setTempEnabled(false);
    setIsConfirmingRevoke(false);
    setPendingAnonymousAccess(undefined);
    setAttributeAwaitingAnswer(undefined);
  };

  const toggleRouting = async (nextEnabled: boolean) => {
    if (nextEnabled) {
      setTempEnabled(true);
      return;
    }
    discardPendingRouting();
    if (!isRoutingStored) {
      return;
    }
    const result = await updateRouterDatabase({
      id: database.id,
      user_attribute: null,
    });
    if ("error" in result) {
      sendFailureToast(result.error);
      return;
    }
    sendToast({ message: t`Database routing disabled` });
  };

  const chooseGrant = async (granted: boolean) => {
    setPendingAnonymousAccess(granted);
    if (attributeAwaitingAnswer === undefined) {
      return;
    }
    setAttributeAwaitingAnswer(undefined);
    await storeRouter(attributeAwaitingAnswer, granted);
  };

  const confirmRevoke = async () => {
    setIsConfirmingRevoke(false);
    // always set here; the check only narrows the type
    if (userAttribute) {
      await writeAnonymousAccess(userAttribute, false);
    }
  };

  const dismissRevoke = () => setIsConfirmingRevoke(false);

  return {
    /** True from a pending enable, before anything is stored. */
    enabled,
    panelReachFraming: getPanelReachFraming(),
    userAttribute,
    isRoutingStored,
    anonymousAccessGranted,
    canChangeAnonymousAccess,
    hasStoppedServingAnonymousVisitors,
    openQuestion: getOpenQuestion(),
    cancelUndoesEnable: tempEnabled,
    toggleRouting,
    chooseUserAttribute,
    changeAnonymousAccess,
    chooseGrant,
    cancelGrantChoice: discardPendingRouting,
    confirmRevoke,
    dismissRevoke,
  };
};
