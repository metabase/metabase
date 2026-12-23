import { createContext, useContext, useMemo } from "react";

import { useSelector } from "metabase/redux";
import type { State } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import * as LibMetric from "metabase-lib/metric";
import Question, { type QuestionCreatorOpts } from "metabase-lib/v1/Question";
import type {
  DatabaseId,
  ParameterValuesMap,
  UnsavedCard,
} from "metabase-types/api";

import {
  type CardMetadataOverrides,
  type MetadataSelectorOpts,
  getMetadata,
  getMetadataUnfiltered,
  withCardMetadataOverrides,
} from "./selectors";

/**
 * Cards whose metadata the hooks of this module use, below the provider, in
 * place of the stored metadata of the cards with the same ids.
 */
export const CardMetadataOverridesContext =
  createContext<CardMetadataOverrides | null>(null);

/**
 * The card metadata overrides in effect, for a component that calls a
 * selector of this module rather than a hook.
 */
export const useCardMetadataOverrides = (): CardMetadataOverrides | null =>
  useContext(CardMetadataOverridesContext);

const getOverriddenMetadata = (
  state: State,
  opts: MetadataSelectorOpts | undefined,
  cardOverrides: CardMetadataOverrides | null,
): Lib.JsMetadata =>
  withCardMetadataOverrides(getMetadata(state, opts), cardOverrides);

/**
 * The metabase-lib provider for a database, built from the mirror.
 *
 * The result is reference-stable for a given state and database, so callers
 * need no memoisation. `getMetadata` memoises the metadata object, and
 * metabase-lib caches the provider on that object keyed by database id
 * (`metabase.lib.js.metadata/metadata-provider`).
 */
export const selectMetadataProvider = (
  state: State,
  databaseId: DatabaseId | null,
  opts?: MetadataSelectorOpts,
): Lib.MetadataProvider =>
  Lib.metadataProvider(databaseId, getMetadata(state, opts));

/**
 * `selectMetadataProvider` with the cards of `cardOverrides` in place of the
 * stored ones, for a component that takes the overrides from
 * `useCardMetadataOverrides` and builds the provider at call time.
 */
export const selectMetadataProviderWithCardOverrides = (
  state: State,
  databaseId: DatabaseId | null,
  cardOverrides: CardMetadataOverrides | null,
): Lib.MetadataProvider =>
  Lib.metadataProvider(
    databaseId,
    getOverriddenMetadata(state, undefined, cardOverrides),
  );

/**
 * `selectMetadataProvider` for components, with the card metadata overrides
 * in effect.
 *
 * Prefer this over reading `getMetadata` and calling `Lib.metadataProvider`,
 * so the metadata object stays inside this module. Code that cannot call
 * a hook, such as a thunk or a `connect` mapper, uses the selector directly.
 */
export const useMetadataProvider = (
  databaseId: DatabaseId | null,
  opts?: MetadataSelectorOpts,
): Lib.MetadataProvider => {
  const cardOverrides = useCardMetadataOverrides();
  return useSelector((state) =>
    Lib.metadataProvider(
      databaseId,
      getOverriddenMetadata(state, opts, cardOverrides),
    ),
  );
};

/**
 * A lookup from database id to provider, for callers that learn the database
 * only at call time, or need one provider per item in a list.
 *
 * A hook cannot be called in a loop, and `useMetadataProvider` wants its
 * database id up front, so neither serves those callers. This returns one
 * function instead, memoised on the metadata object so that `useSelector`
 * sees a stable value and only re-renders when the metadata really changes.
 */
/**
 * Builds the provider for one database. A caller that needs providers for
 * several databases, or that only learns the database at call time, takes this
 * rather than a provider.
 */
export type MetadataProviderFactory = (
  databaseId: DatabaseId | null,
) => Lib.MetadataProvider;

const providerFactories = new WeakMap<
  Lib.JsMetadata,
  MetadataProviderFactory
>();

export const selectMetadataProviderFactory = (
  state: State,
): MetadataProviderFactory => {
  const metadata = getMetadata(state);
  const cached = providerFactories.get(metadata);

  if (cached) {
    return cached;
  }

  const factory: MetadataProviderFactory = (databaseId) =>
    Lib.metadataProvider(databaseId, metadata);
  providerFactories.set(metadata, factory);

  return factory;
};

/**
 * `selectMetadataProviderFactory` for components.
 */
export const useMetadataProviderFactory = (): MetadataProviderFactory =>
  useSelector(selectMetadataProviderFactory);

/**
 * Metric providers span databases, so they take no database id.
 *
 * Unlike `Lib.metadataProvider`, `LibMetric.metadataProvider` builds a fresh
 * provider on every call, and each one carries its own cache. Memoise on the
 * metadata object so a provider survives as long as the metadata behind it.
 */
const metricProviders = new WeakMap<
  Lib.JsMetadata,
  LibMetric.MetadataProvider
>();

export const selectMetricMetadataProvider = (
  state: State,
): LibMetric.MetadataProvider => {
  const metadata = getMetadata(state);
  const cached = metricProviders.get(metadata);

  if (cached) {
    return cached;
  }

  const provider = LibMetric.metadataProvider(metadata);
  metricProviders.set(metadata, provider);

  return provider;
};

/**
 * `selectMetricMetadataProvider` for components.
 */
export const useMetricMetadataProvider = (): LibMetric.MetadataProvider =>
  useSelector(selectMetricMetadataProvider);

/**
 * `selectMetadataProvider` over hidden tables and sensitive fields as well.
 */
export const selectMetadataProviderUnfiltered = (
  state: State,
  databaseId: DatabaseId | null,
): Lib.MetadataProvider =>
  Lib.metadataProvider(databaseId, getMetadataUnfiltered(state));

/**
 * `useMetadataProvider` over hidden tables and sensitive fields as well.
 */
export const useMetadataProviderUnfiltered = (
  databaseId: DatabaseId | null,
): Lib.MetadataProvider =>
  useSelector((state) => selectMetadataProviderUnfiltered(state, databaseId));

/**
 * A v1 `Question` for a card.
 *
 * The `Question` constructor takes the metadata object, so building one
 * outside this module means holding that object.
 *
 * Takes `UnsavedCard`, which `Card` extends, because a question does not need
 * to be saved. What it does need is a `dataset_query`, so a `VirtualCard` (a
 * text, heading or link dashcard) is still rejected.
 */
export const selectQuestionFromCard = (
  state: State,
  card: UnsavedCard,
  parameterValues?: ParameterValuesMap,
  opts?: MetadataSelectorOpts,
): Question => new Question(card, getMetadata(state, opts), parameterValues);

/**
 * A v1 `Question` for a draft that has no card yet, such as an ad-hoc query.
 */
export const selectQuestionFromOpts = (
  state: State,
  opts: Omit<QuestionCreatorOpts, "metadata">,
): Question => Question.create({ ...opts, metadata: getMetadata(state) });

/**
 * `selectQuestionFromCard` for components, as a builder rather than a question.
 *
 * A `Question` is a fresh object on every call, so a hook returning one would
 * re-render its component on every store action. The builder is memoised on
 * the metadata object instead, which keeps it stable in a dependency array
 * and leaves the caller's own `useMemo` unchanged.
 */
export type CardQuestionBuilder = (
  card: UnsavedCard,
  parameterValues?: ParameterValuesMap,
) => Question;

const cardQuestionBuilders = new WeakMap<Lib.JsMetadata, CardQuestionBuilder>();

/**
 * `selectQuestionFromCard` as a builder, for `createSelector` inputs and for
 * components. Memoised on the metadata object so it is stable in a
 * dependency array and as a selector result.
 */
const cardQuestionBuilder = (metadata: Lib.JsMetadata): CardQuestionBuilder => {
  const cached = cardQuestionBuilders.get(metadata);

  if (cached) {
    return cached;
  }

  const build = (card: UnsavedCard, parameterValues?: ParameterValuesMap) =>
    new Question(card, metadata, parameterValues);
  cardQuestionBuilders.set(metadata, build);

  return build;
};

export const selectQuestionFromCardBuilder = (
  state: State,
  opts?: MetadataSelectorOpts,
): CardQuestionBuilder => cardQuestionBuilder(getMetadata(state, opts));

/**
 * `selectQuestionFromCardBuilder` with the cards of `cardOverrides` in place of
 * the stored ones, for a component that is not below their provider.
 */
export const selectQuestionFromCardBuilderWithCardOverrides = (
  state: State,
  cardOverrides: CardMetadataOverrides | null,
  opts?: MetadataSelectorOpts,
): CardQuestionBuilder =>
  cardQuestionBuilder(getOverriddenMetadata(state, opts, cardOverrides));

/**
 * `selectQuestionFromCardBuilder` for components that build at call time: in a
 * callback, in an effect, or once per item in a list. A component that wants
 * one question for one card takes `useQuestionFromCard` instead.
 */
export const useQuestionFromCardBuilder = (
  opts?: MetadataSelectorOpts,
): CardQuestionBuilder => {
  const cardOverrides = useCardMetadataOverrides();
  return useSelector((state) =>
    cardQuestionBuilder(getOverriddenMetadata(state, opts, cardOverrides)),
  );
};

/**
 * The `Question` for a card, or `undefined` when there is no card to build
 * from. Memoised on the card and on the metadata behind it, so the result
 * holds one reference for as long as both do.
 */
export function useQuestionFromCard(
  card: UnsavedCard,
  opts?: MetadataSelectorOpts,
): Question;
export function useQuestionFromCard(
  card: UnsavedCard | null | undefined,
  opts?: MetadataSelectorOpts,
): Question | undefined;
export function useQuestionFromCard(
  card: UnsavedCard | null | undefined,
  opts?: MetadataSelectorOpts,
): Question | undefined {
  const buildQuestion = useQuestionFromCardBuilder(opts);

  return useMemo(
    () => (card == null ? undefined : buildQuestion(card)),
    [buildQuestion, card],
  );
}

export type DraftQuestionBuilder = (
  opts: Omit<QuestionCreatorOpts, "metadata">,
) => Question;

const draftQuestionBuilders = new WeakMap<
  Lib.JsMetadata,
  DraftQuestionBuilder
>();

/**
 * `selectQuestionFromOpts` as a builder. A builder for the same reason as
 * `selectQuestionFromCardBuilder`.
 */
const draftQuestionBuilder = (
  metadata: Lib.JsMetadata,
): DraftQuestionBuilder => {
  const cached = draftQuestionBuilders.get(metadata);

  if (cached) {
    return cached;
  }

  const build = (opts: Omit<QuestionCreatorOpts, "metadata">) =>
    Question.create({ ...opts, metadata });
  draftQuestionBuilders.set(metadata, build);

  return build;
};

export const selectQuestionFromOptsBuilder = (
  state: State,
): DraftQuestionBuilder => draftQuestionBuilder(getMetadata(state));

/**
 * `selectQuestionFromOptsBuilder` for components. A builder rather than a
 * question, because a draft's options are assembled at call time.
 */
export const useQuestionFromOptsBuilder = (): DraftQuestionBuilder => {
  const cardOverrides = useCardMetadataOverrides();
  return useSelector((state) =>
    draftQuestionBuilder(
      getOverriddenMetadata(state, undefined, cardOverrides),
    ),
  );
};
