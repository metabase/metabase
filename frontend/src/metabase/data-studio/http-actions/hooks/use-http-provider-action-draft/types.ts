import type {
  HttpActionProviderConfigValue,
  HttpActionProviderDefinition,
  ResolvedHttpAction,
} from "metabase-types/api";

/** An `http_action_provider` as its editor changes it, with its name. */
export type HttpProviderActionEditorDraft = {
  name: string;
  /** Starts as the stored map, and an edit changes only what it's about, so the rest stays as it's stored. */
  definition: HttpActionProviderDefinition;
};

/** A config value as its input reports it: a number that isn't one is NaN, and a cleared one undefined. */
export type HttpProviderConfigDraftValue =
  | HttpActionProviderConfigValue
  | undefined;

/** What the draft resolves to, which it resolves again once edits pause. */
export type HttpProviderActionResolution = {
  /** The last request the draft resolved to, which a refused resolve doesn't replace; undefined until it first resolves. */
  resolved: ResolvedHttpAction | undefined;
  /** Whether `resolved` is what the draft as it is now resolves to, not one from before an edit. */
  isCurrent: boolean;
  /** Why the draft as it is now was refused, once it's been resolved. */
  error: unknown;
};
