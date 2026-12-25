import { isFulfilled } from "@reduxjs/toolkit";
import { useCallback, useMemo } from "react";

import { useMetabotContext, useMetabotPrompt } from "metabase/metabot";
import { useDispatch, useSelector } from "metabase/redux";

import { trackMetabotRequestSent } from "../analytics";
import type { MetabotProfileId } from "../constants";
import {
  type MetabotAgentId,
  type MetabotPromptSubmissionResult,
  type MetabotUserChatMessage,
  cancelInflightConversationRequests,
  fetchConversationSnapshot,
  getActiveToolCalls,
  getContextUsagePercent,
  getConversationForkedFrom,
  getConversationTitle,
  getDebugMode,
  getIncompleteTurn,
  getIsConversationProcessing,
  getLongChatNotice,
  getMessages,
  getMetabotEntityId,
  getMetabotReactionsState,
  getMetabotRequestEntityId,
  getProfileOverride,
  retryPrompt,
  setProfileOverride as setProfileOverrideAction,
  submitInput as submitInputAction,
} from "../state";

import { useIsFullPageMetabot } from "./use-is-full-page-metabot";

export type SubmitInputOptions = {
  profile?: MetabotProfileId | undefined;
  focusInput?: boolean;
  onBeforeSubmit?: () => void;
};

/**
 * Drive a conversation by id rather than through a surface. Two surfaces showing the same
 * conversation observe one record, so neither can fall behind the other. The unsent draft
 * belongs to `agentId`, so the surfaces of one agent share it and other agents do not.
 */
export const useMetabotConversation = (
  conversationId: string,
  agentId: MetabotAgentId,
) => {
  const dispatch = useDispatch();
  const { getChatContext } = useMetabotContext();
  const { prompt, setPrompt, promptInputRef } = useMetabotPrompt(agentId);

  const isFullPageMetabot = useIsFullPageMetabot();

  const metabotRequestEntityId = useSelector((state) =>
    getMetabotRequestEntityId(state, conversationId),
  );

  const prepareRetryIfUnsuccesful = useCallback(
    (result: MetabotPromptSubmissionResult) => {
      if (!result.success && result.shouldRetry) {
        promptInputRef?.current?.focus();
        setPrompt(result.prompt);
      }
    },
    [promptInputRef, setPrompt],
  );

  const setProfileOverride = useCallback(
    (profile: MetabotProfileId | undefined) => {
      dispatch(setProfileOverrideAction({ conversationId, profile }));
    },
    [dispatch, conversationId],
  );

  const submitInput = useCallback(
    async (
      prompt: string | Omit<MetabotUserChatMessage, "id" | "role">,
      options?: SubmitInputOptions,
    ) => {
      setPrompt("");
      options?.onBeforeSubmit?.();

      if (options?.focusInput) {
        promptInputRef?.current?.focus();
      }

      const action = await dispatch(
        submitInputAction({
          ...(typeof prompt === "string"
            ? { type: "text", message: prompt }
            : prompt),
          context: await getChatContext(),
          conversationId,
          metabot_id: metabotRequestEntityId,
          profile: options?.profile,
          isFullPageMetabot,
        }),
      );

      trackMetabotRequestSent();

      if (isFulfilled(action)) {
        prepareRetryIfUnsuccesful(action.payload);
      }

      return action;
    },
    [
      dispatch,
      getChatContext,
      metabotRequestEntityId,
      prepareRetryIfUnsuccesful,
      conversationId,
      promptInputRef,
      setPrompt,
      isFullPageMetabot,
    ],
  );

  const retryMessage = useCallback(
    async (messageId: string, options?: { profile?: MetabotProfileId }) => {
      const context = await getChatContext();
      const action = await dispatch(
        retryPrompt({
          messageId,
          context,
          metabot_id: metabotRequestEntityId,
          conversationId,
          profile: options?.profile,
          isFullPageMetabot,
        }),
      );
      if (isFulfilled(action)) {
        prepareRetryIfUnsuccesful(action.payload);
      }
    },
    [
      dispatch,
      getChatContext,
      metabotRequestEntityId,
      prepareRetryIfUnsuccesful,
      conversationId,
      isFullPageMetabot,
    ],
  );

  const incompleteTurn = useSelector((state) =>
    getIncompleteTurn(state, conversationId),
  );

  const longChatNotice = useSelector((state) =>
    getLongChatNotice(state, conversationId),
  );
  const isContextWindowFull = longChatNotice === "full";

  const continueResponse = useMemo(() => {
    const resumePrompt = incompleteTurn?.resumePrompt;
    // A full window is judged against the current model, so a turn that could
    // be resumed when it ran may not fit anymore; the composer hides for the
    // same reason.
    return resumePrompt && !isContextWindowFull
      ? (options?: SubmitInputOptions) => submitInput(resumePrompt, options)
      : undefined;
  }, [incompleteTurn, isContextWindowFull, submitInput]);

  const cancelRequest = useCallback(() => {
    dispatch(cancelInflightConversationRequests(conversationId));
  }, [dispatch, conversationId]);

  /** Drops the unsent draft and loads the saved state of the conversation again. */
  const refreshConversation = useCallback(() => {
    setPrompt("");
    dispatch(fetchConversationSnapshot(conversationId));
  }, [dispatch, conversationId, setPrompt]);

  return {
    conversationId,
    prompt,
    setPrompt,
    promptInputRef,
    setProfileOverride,
    submitInput,
    retryMessage,
    continueResponse,
    cancelRequest,
    refreshConversation,
    metabotEntityId: useSelector(getMetabotEntityId),
    profile: useSelector((state) => getProfileOverride(state, conversationId)),
    title: useSelector((state) => getConversationTitle(state, conversationId)),
    forkedFromConversationId: useSelector((state) =>
      getConversationForkedFrom(state, conversationId),
    ),
    messages: useSelector((state) => getMessages(state, conversationId)),
    isDoingScience: useSelector((state) =>
      getIsConversationProcessing(state, conversationId),
    ),
    longChatNotice,
    incompleteTurn,
    isContextWindowFull,
    contextWindowPercentUsage: useSelector((state) =>
      getContextUsagePercent(state, conversationId),
    ),
    activeToolCalls: useSelector((state) =>
      getActiveToolCalls(state, conversationId),
    ),
    debugMode: useSelector(getDebugMode),
    reactions: useSelector(getMetabotReactionsState),
  };
};
