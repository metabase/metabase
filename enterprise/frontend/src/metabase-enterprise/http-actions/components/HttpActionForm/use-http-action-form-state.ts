import { useFormikContext } from "formik";
import { useMemo, useState } from "react";
import { useLatest } from "react-use";
import _ from "underscore";

import type { HttpAction, HttpActionDraft } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { isErrorKeyIn } from "./ErrorList";
import {
  type FormErrors,
  getFirstError,
  getMissingNameMessage,
  getNotNumberErrors,
} from "./errors";
import {
  type DraftResolution,
  useDraftResolution,
} from "./use-draft-resolution";

type HttpActionFormConfig<V extends { name: string }, S> = {
  /** The saved action, undefined for a new one. Only its first value is read: `onSaved` replaces it. */
  action: HttpAction | undefined;
  /** The definition an action holds as the server stores it: its `http_action` or its `http_action_provider`. */
  getStored: (action: HttpAction) => S | undefined;
  /** The definition of `values`; undefined while a part doesn't parse, as a JSON body. */
  build: (values: V) => S | undefined;
  /** What a save, test and resolve of `definition` send besides the name. */
  toDraft: (definition: S) => HttpActionDraft;
  /** The form's own client checks; a number input's text that isn't a number is checked for every form. */
  getClientErrors?: (values: V) => FormErrors;
  /**
   * What the values don't have yet for a test or a resolve, as a tooltip rather than an error, so a new action doesn't
   * open red. A save needs it too, and a name.
   */
  getMissingTest: (values: V) => string | undefined;
  /** Resolves the draft as it opens too, not only once it differs from the saved one. */
  resolveUnchanged?: boolean;
};

export type HttpActionFormResolution = DraftResolution & {
  /** What keeps the draft from being resolved: what it's missing for a test, or a client error not about its name. */
  blocker: string | undefined;
};

export type HttpActionFormState<V> = {
  /** The same object while it stays equal. */
  draft: HttpActionDraft | undefined;
  /** The server's newer answer, a refused save or the last resolve, with the client checks over it. */
  errors: FormErrors;
  /** Whether a save would change the action, or the values hold something a save would refuse or lose. */
  isDirty: boolean;
  /** What's missing, else the first client error, else the first error of the last resolve. */
  saveBlocker: string | undefined;
  /** As `saveBlocker`, for a test: neither the name nor what only a save needs keeps a draft from being tested. */
  testBlocker: string | undefined;
  resolution: HttpActionFormResolution;
  /**
   * Shows the errors a save of `values` was refused with until the next resolve answers, and those about the name
   * while the name is the one it sent.
   */
  onSaveRefused: (values: V, errors: FormErrors) => void;
  /** Makes `values` and what `saved` holds the saved state that the values are compared with. */
  onSaved: (values: V, saved: HttpAction) => void;
  /** Puts back the saved values and drops a save's errors. */
  cancel: () => void;
};

/**
 * The state of an HTTP action's form, inside its `FormProvider`: the draft it sends, its errors and blockers, whether
 * it's changed, and what the server resolves it to once edits pause.
 */
export function useHttpActionFormState<V extends { name: string }, S>({
  action,
  getStored,
  build,
  toDraft,
  getClientErrors,
  getMissingTest,
  resolveUnchanged = false,
}: HttpActionFormConfig<V, S>): HttpActionFormState<V> {
  const { values, initialValues, resetForm } = useFormikContext<V>();
  const getDraft = (current: V, savedValues: V, stored: S | undefined) => {
    const definition = buildKeepingStored(build, current, savedValues, stored);
    return definition !== undefined ? toDraft(definition) : undefined;
  };
  const getSavedState = (savedValues: V, stored: S | undefined) => ({
    values: savedValues,
    stored,
    draft: getDraft(savedValues, savedValues, stored),
  });
  const [saved, setSaved] = useState(() =>
    getSavedState(
      initialValues,
      action !== undefined ? getStored(action) : undefined,
    ),
  );
  const [refusal, setRefusal] = useState<{
    errors: FormErrors;
    /** The resolve errors when the save was refused: once they're replaced, a newer check has answered. */
    base: FormErrors;
    /** The name the save sent, which no resolve checks. */
    name: string;
  }>();

  const draft = useEqualValue(getDraft(values, saved.values, saved.stored));
  const clientErrors = useMemo(
    () => ({ ...getClientErrors?.(values), ...getNotNumberErrors(values, "") }),
    [getClientErrors, values],
  );
  const missingTest = getMissingTest(values);
  const isDraftChanged = !_.isEqual(draft, saved.draft);
  const blocker = missingTest ?? getFirstError(withoutNameErrors(clientErrors));

  const resolution = useDraftResolution(
    (resolveUnchanged || isDraftChanged) && blocker === undefined
      ? draft
      : undefined,
  );
  const latestResolveErrors = useLatest(resolution.errors);
  const serverErrors = useMemo(() => {
    if (refusal === undefined || refusal.base !== resolution.errors) {
      return resolution.errors;
    }
    return refusal.name === values.name
      ? refusal.errors
      : withoutNameErrors(refusal.errors);
  }, [refusal, resolution.errors, values.name]);
  const errors = useMemo(
    () => ({ ...serverErrors, ...clientErrors }),
    [serverErrors, clientErrors],
  );

  return {
    draft,
    errors,
    isDirty:
      values.name !== saved.values.name ||
      // what a save would refuse or lose, such as a row without a name, is a change too
      getFirstError(clientErrors) !== undefined ||
      isDraftChanged,
    saveBlocker:
      getMissingNameMessage(values.name) ??
      missingTest ??
      getFirstError(clientErrors) ??
      getFirstError(resolution.errors),
    testBlocker: blocker ?? getFirstError(withoutNameErrors(resolution.errors)),
    resolution: { ...resolution, blocker },
    onSaveRefused: (submittedValues, saveErrors) =>
      setRefusal({
        errors: saveErrors,
        base: latestResolveErrors.current,
        name: submittedValues.name,
      }),
    onSaved: (submittedValues, savedAction) => {
      setSaved(getSavedState(submittedValues, getStored(savedAction)));
      setRefusal(undefined);
    },
    cancel: () => {
      resetForm({ values: saved.values });
      setRefusal(undefined);
    },
  };
}

function withoutNameErrors(errors: FormErrors): FormErrors {
  return _.omit(errors, (_message, key) => isErrorKeyIn(key, "name"));
}

/** `value`, as the same object while it stays deeply equal, so that a value rebuilt on each render isn't a new one. */
function useEqualValue<T>(value: T): T {
  const [current, setCurrent] = useState(value);
  if (_.isEqual(current, value)) {
    return current;
  }
  setCurrent(value);
  return value;
}

/**
 * What `build` makes of `values`, with each part that means what the same part of `savedValues` means written as it is
 * in `stored`, the saved definition, which is exported to git as it's sent: a save that rewrote parts it didn't change
 * would conflict with edits made there. Undefined when `build` gives undefined for `values`.
 */
export function buildKeepingStored<V, S>(
  build: (values: V) => S | undefined,
  values: V,
  savedValues: V,
  stored: S | undefined,
): S | undefined {
  const built = build(values);
  const asBuilt = stored !== undefined ? build(savedValues) : undefined;
  if (built === undefined || asBuilt === undefined) {
    return built;
  }
  // each part is `built`'s, or `stored`'s at the same path where it means what `built`'s does, so the shape is `S`
  return keepStored(built, asBuilt, stored) as S;
}

/**
 * `built`, with each part that equals the same part of `asBuilt` written as it is in `stored`. Maps are compared key by
 * key, so a stored key that a build leaves out, such as an empty `result`, comes back; list items are matched by
 * `slug` when they have one, as parameters do, and by place otherwise.
 */
function keepStored(
  built: unknown,
  asBuilt: unknown,
  stored: unknown,
): unknown {
  if (_.isEqual(built, asBuilt)) {
    return stored;
  }
  if (Array.isArray(built) && Array.isArray(asBuilt) && Array.isArray(stored)) {
    return built.map((item, index) =>
      keepStored(
        item,
        findItem(asBuilt, item, index),
        findItem(stored, item, index),
      ),
    );
  }
  if (
    isMap(stored) &&
    isMap(asBuilt) &&
    (isMap(built) || built === undefined)
  ) {
    const keys = _.union(Object.keys(built ?? {}), Object.keys(stored));
    const kept = Object.fromEntries(
      keys.flatMap((key) => {
        const value = keepStored(built?.[key], asBuilt[key], stored[key]);
        return value !== undefined ? [[key, value]] : [];
      }),
    );
    // a part that's gone stays gone, unless a stored key that a build leaves out is all that's left of it
    return built === undefined && _.isEmpty(kept) ? undefined : kept;
  }
  return built;
}

function isMap(value: unknown): value is Record<string, unknown> {
  return isObject(value) && !Array.isArray(value);
}

function findItem(items: unknown[], item: unknown, index: number): unknown {
  const slug = isMap(item) ? item.slug : undefined;
  return typeof slug === "string"
    ? items.find((other) => isMap(other) && other.slug === slug)
    : items[index];
}
