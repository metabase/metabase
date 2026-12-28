import { isFulfilled, isRejected } from "@reduxjs/toolkit";
import { useCallback, useMemo, useState } from "react";

import type { ProcessedChatResponse } from "metabase/api/ai-streaming/process-stream";
import {
  METABOT_ERR_MSG,
  METABOT_PROFILE_OVERRIDES,
} from "metabase/metabot/constants";
import {
  type MetabotAgentTurnDisplayError,
  addDeveloperMessage,
  getMetabotConversation,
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

type SubmitInputResult = Awaited<
  ReturnType<ReturnType<typeof useMetabotAgent>["submitInput"]>
>;

const responseHasCodeEdit = (action: SubmitInputResult) => {
  return (
    isFulfilled(action) &&
    action.payload.data?.processedResponse.data.some(
      (dp) => dp.type === "data-code_edit",
    )
  );
};

// Text before the last tool call narrates the work, so only the text after it is
// the reply. That includes a notice from the agent loop, such as why it stopped.
const getClosingText = (
  messages: ReturnType<typeof getMetabotConversation>["messages"],
) => {
  const lastUserIndex = messages.findLastIndex(
    (message) => message.role === "user",
  );
  const parts = messages
    .slice(lastUserIndex + 1)
    .flatMap((message) => message.parts);
  const lastNonTextIndex = parts.findLastIndex((part) => part.type !== "text");
  return parts
    .slice(lastNonTextIndex + 1)
    .flatMap((part) => (part.type === "text" ? [part.message] : []))
    .join("\n\n")
    .trim();
};

const getClarification = (toolCalls: ProcessedChatResponse["toolCalls"]) => {
  const call = toolCalls.findLast(
    (call) => call.toolName === "ask_for_sql_clarification",
  );
  return call?.state === "result" && typeof call.value === "string"
    ? call.value.trim()
    : "";
};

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

      const nextError =
        isFulfilled(action) && !action.payload.success && action.payload.error;

      if (
        isRejected(action) ||
        (isFulfilled(action) && !action.payload?.success) ||
        !responseHasCodeEdit(action)
      ) {
        // A failed turn can leave partial text, and a slash command sends no
        // request, so only a turn that returned data has a reply to show.
        const response = isFulfilled(action)
          ? action.payload.data?.processedResponse
          : undefined;
        const reply =
          response &&
          (getClarification(response.toolCalls) ||
            getClosingText(
              getMetabotConversation(store.getState(), "sql").messages,
            ));
        const error = nextError || {
          type: "message",
          message: reply || METABOT_ERR_MSG.default,
        };

        setError(error);
      } else {
        onGenerated?.();
      }
    },
    [submitInput, onGenerated, store],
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
