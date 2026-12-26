import type React from "react";
import {
  type RefObject,
  createContext,
  createRef,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import _ from "underscore";

import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { dayjs } from "metabase/dayjs";
import { useStore } from "metabase/redux";
import type { State } from "metabase/redux/store";
import type { MetabotChatContext } from "metabase-types/api";

import type { MetabotAgentId } from "./state";

export type ChatContextProviderFn = (
  state: State,
) => Promise<Partial<MetabotChatContext> | void>;

export type DeregisterChatContextProviderFn = () => void;

// internal type so we can support tiptap editor and textarea as inputs
export type MetabotPromptInputRef = {
  focus: () => void;
  getValue?: () => string;
  scrollHeight: number;
  scrollTop: number;
};

export type MetabotCtx = {
  /** The unsent draft of each agent. An agent with no entry has an empty draft. */
  prompts: Partial<Record<MetabotAgentId, string>>;
  setPrompt: (agentId: MetabotAgentId, prompt: string) => void;
  /** The same ref for each call with the same agent. */
  getPromptInputRef: (
    agentId: MetabotAgentId,
  ) => RefObject<MetabotPromptInputRef | null> | undefined;

  getChatContext: () => Promise<MetabotChatContext>;
  registerChatContextProvider: (
    fn: ChatContextProviderFn,
  ) => DeregisterChatContextProviderFn;
};

export const defaultContext: MetabotCtx = {
  prompts: {},
  setPrompt: () => {},
  getPromptInputRef: () => undefined,

  getChatContext: () =>
    Promise.resolve({
      user_is_viewing: [],
      current_time_with_timezone: dayjs.tz(dayjs()).format(),
      capabilities: [],
    }),
  registerChatContextProvider: () => () => {},
};

export const MetabotContext = createContext<MetabotCtx>(defaultContext);

export const useMetabotContext = () => {
  const context = useContext(MetabotContext);
  if (!context) {
    throw new Error("useMetabotContext must be used within a MetabotProvider");
  }

  return context;
};

/**
 * The unsent draft and the input ref of one agent. Each agent has its own
 * draft, so a draft typed for one agent never goes to another agent.
 */
export const useMetabotPrompt = (agentId: MetabotAgentId) => {
  const { prompts, setPrompt, getPromptInputRef } = useMetabotContext();
  const setAgentPrompt = useCallback(
    (prompt: string) => setPrompt(agentId, prompt),
    [setPrompt, agentId],
  );
  return {
    prompt: prompts[agentId] ?? "",
    setPrompt: setAgentPrompt,
    promptInputRef: getPromptInputRef(agentId),
  };
};

export const useRegisterMetabotContextProvider = (
  providerFn: ChatContextProviderFn,
  dependencies: React.DependencyList = [],
) => {
  const { registerChatContextProvider } = useMetabotContext();

  // eslint-disable-next-line react-hooks/exhaustive-deps
  const cachedProviderFn = useMemo(() => providerFn, dependencies);

  useEffect(() => {
    const deregister = registerChatContextProvider(cachedProviderFn);
    return () => deregister();
  }, [cachedProviderFn, registerChatContextProvider]);
};

const mergeCtx = (
  ctx: MetabotChatContext,
  partialCtx: Partial<MetabotChatContext>,
): MetabotChatContext => {
  return {
    ...ctx,
    ...partialCtx,
    user_is_viewing: partialCtx.user_is_viewing
      ? [...ctx.user_is_viewing, ...partialCtx.user_is_viewing]
      : ctx.user_is_viewing,
  };
};

export const MetabotProvider = ({
  children,
}: {
  children: React.ReactNode;
}) => {
  /* Metabot input */
  const [prompts, setPrompts] = useState<MetabotCtx["prompts"]>({});
  const setPrompt = useCallback((agentId: MetabotAgentId, prompt: string) => {
    setPrompts((prompts) =>
      (prompts[agentId] ?? "") === prompt
        ? prompts
        : { ...prompts, [agentId]: prompt },
    );
  }, []);
  const promptInputRefsRef = useRef(
    new Map<MetabotAgentId, RefObject<MetabotPromptInputRef | null>>(),
  );
  const getPromptInputRef = useCallback((agentId: MetabotAgentId) => {
    const refs = promptInputRefsRef.current;
    const existingRef = refs.get(agentId);
    if (existingRef) {
      return existingRef;
    }
    const ref = createRef<MetabotPromptInputRef>();
    refs.set(agentId, ref);
    return ref;
  }, []);

  /* Metabot context */
  const providerFnsRef = useRef<Set<ChatContextProviderFn>>(new Set());
  const store = useStore();

  const getChatContext = useCallback(async () => {
    const state = store.getState();
    const providerFns = [...providerFnsRef.current];

    const hasDataAccess = canUserCreateQueries(state);
    const hasNativeWrite = canUserCreateNativeQueries(state);

    let ctx: MetabotChatContext = {
      user_is_viewing: [],
      current_time_with_timezone: dayjs.tz(dayjs()).format(),
      // Unjustified type cast. FIXME
      capabilities: _.compact([
        hasDataAccess && "permission:save_questions",
        hasNativeWrite && "permission:write_sql_queries",
      ]) as string[],
    };

    for (const providerFn of providerFns) {
      try {
        const partialCtx = await providerFn(state);
        if (partialCtx) {
          ctx = mergeCtx(ctx, partialCtx);
        }
      } catch (err) {
        console.error("A metabot chat context provider failed:", err);
      }
    }

    return ctx;
  }, [store]);

  const registerChatContextProvider = useCallback(
    (providerFn: ChatContextProviderFn) => {
      providerFnsRef.current.add(providerFn);
      return () => providerFnsRef.current.delete(providerFn);
    },
    [],
  );

  return (
    <MetabotContext.Provider
      value={{
        prompts,
        setPrompt,
        getPromptInputRef,
        getChatContext,
        registerChatContextProvider,
      }}
    >
      {children}
    </MetabotContext.Provider>
  );
};
