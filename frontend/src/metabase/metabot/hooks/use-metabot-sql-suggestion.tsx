import { isFulfilled } from "@reduxjs/toolkit";
import { useCallback, useMemo, useState } from "react";

import type { ProcessedChatResponse } from "metabase/api/ai-streaming/process-stream";
import {
  METABOT_ERR_MSG,
  METABOT_PROFILE_OVERRIDES,
} from "metabase/metabot/constants";
import {
  type MetabotAgentTurnDisplayError,
  addDeveloperMessage,
  cancelInflightAgentRequests,
  getMetabotConversation,
  getMetabotConversationId,
  getMetabotSuggestedCodeEdit,
  removeSuggestedCodeEdit,
  startNewConversation,
} from "metabase/metabot/state";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import type { SuggestionModel } from "metabase/rich_text_editing/tiptap/extensions/shared/types";
import type { DatabaseId } from "metabase-types/api";

import { useMetabotAgent } from "./use-metabot-agent";

export interface UseMetabotSQLSuggestionOptions {
  databaseId: DatabaseId | null;
  bufferId: string;
  onGenerated?: () => void;
}

// Text before the last tool call narrates the work, so only the text after it is
// the reply. That includes a notice from the agent loop, such as why it stopped.
const getClosingText = (
  messages: ReturnType<typeof getMetabotConversation>["messages"],
) => {
  const parts = messages.flatMap((message) => message.parts);
  const lastBoundaryIndex = parts.findLastIndex(
    (part) => part.role === "user" || part.type === "tool_call",
  );
  return parts
    .slice(lastBoundaryIndex + 1)
    .flatMap((part) => (part.type === "text" ? [part.message] : []))
    .join("\n\n")
    .trim();
};

const getClarification = (toolCalls: ProcessedChatResponse["toolCalls"]) =>
  toolCalls
    .flatMap((call) =>
      call.toolName === "ask_for_sql_clarification" &&
      call.state === "result" &&
      typeof call.value === "string"
        ? [call.value.trim()]
        : [],
    )
    .at(-1);

// The model's text is unfinished. A turn that reached its step limit is not here,
// because the agent loop ends it with an explanation.
const isCutOff = ({ finishReason }: ProcessedChatResponse) =>
  finishReason === "length" ||
  finishReason === "content-filter" ||
  finishReason === "other";

// A tool that fails in the same step as a question adds a notice, so show both.
const getReply = (
  response: ProcessedChatResponse,
  messages: ReturnType<typeof getMetabotConversation>["messages"],
) =>
  [
    getClarification(response.toolCalls),
    isCutOff(response) ? "" : getClosingText(messages),
  ]
    .filter(Boolean)
    .join("\n\n");

export function useMetabotSQLSuggestion({
  bufferId,
  onGenerated,
}: UseMetabotSQLSuggestionOptions) {
  const { isDoingScience, submitInput, cancelRequest, conversationId } =
    useMetabotAgent("sql");

  const [error, setError] = useState<MetabotAgentTurnDisplayError>();

  const dispatch = useDispatch();
  const store = useStore();
  const source = useSelector((state) =>
    getMetabotSuggestedCodeEdit(state, bufferId),
  )?.value;

  const generate = useCallback(
    async ({
      prompt,
    }: {
      prompt: string;
      sourceSql?: string;
      referencedEntities?: unknown;
    }) => {
      setError(undefined);
      const action = await submitInput(prompt, {
        profile: METABOT_PROFILE_OVERRIDES.SQL,
        preventOpenSidebar: true,
      });

      // Only a turn that succeeded has a response. A failed turn can leave partial
      // text in the conversation, and a slash command sends no request.
      const payload = isFulfilled(action) ? action.payload : undefined;
      const response = payload?.data?.processedResponse;

      // The user can start a new conversation while this turn runs, by changing
      // the database. A reply to the old one would have lost its context.
      const state = store.getState();
      if (getMetabotConversationId(state, "sql") !== conversationId) {
        return;
      }

      if (response?.data.some((part) => part.type === "data-code_edit")) {
        onGenerated?.();
        return;
      }

      const failure = payload?.success === false ? payload.error : undefined;
      const reply =
        response &&
        getReply(response, getMetabotConversation(state, "sql").messages);

      setError(
        failure ?? {
          type: "message",
          message: reply || METABOT_ERR_MSG.default,
        },
      );
    },
    [submitInput, onGenerated, store, conversationId],
  );

  const reject = useCallback(() => {
    dispatch(
      addDeveloperMessage({
        conversationId,
        message: `User rejected the following suggestion:\n\n${source}`,
      }),
    );
  }, [dispatch, source, conversationId]);

  const clear = useCallback(() => {
    dispatch(removeSuggestedCodeEdit(bufferId));
  }, [dispatch, bufferId]);

  const reset = useCallback(() => {
    setError(undefined);
    // Before the new conversation starts, since this cancels the current one's
    // requests. Their SQL would be for the previous database.
    dispatch(cancelInflightAgentRequests("sql"));
    dispatch(removeSuggestedCodeEdit(bufferId));
    dispatch(startNewConversation({ agentId: "sql" }));
  }, [dispatch, bufferId]);

  const suggestionModels: SuggestionModel[] = useMemo(
    () => ["dataset", "table"],
    [],
  );

  return {
    source,
    isLoading: isDoingScience,
    generate,
    error,
    cancelRequest,
    clear,
    reject,
    reset,
    suggestionModels,
  };
}
