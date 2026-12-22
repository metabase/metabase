import { isFulfilled, isRejected } from "@reduxjs/toolkit";
import { useCallback, useMemo, useState } from "react";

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

// The text of the agent's messages since the last user message.
const getTurnReply = (
  messages: ReturnType<typeof getMetabotConversation>["messages"],
) => {
  const lastUserIndex = messages.findLastIndex(
    (message) => message.role === "user",
  );
  return messages
    .slice(lastUserIndex + 1)
    .flatMap((message) => (message.role === "agent" ? message.parts : []))
    .flatMap((part) => (part.type === "text" ? [part.message] : []))
    .join("\n\n")
    .trim();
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
        // The SQL profile must call a tool at every step, so a turn's text is a notice the agent loop wrote for the
        // user, such as why it stopped.
        const reply = isFulfilled(action)
          ? getTurnReply(
              getMetabotConversation(store.getState(), "sql").messages,
            )
          : "";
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
