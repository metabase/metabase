import { useFormikContext } from "formik";
import { useMemo, useState } from "react";
import { useLatest } from "react-use";
import _ from "underscore";

import type { HttpAction, HttpActionDraft } from "metabase-types/api";

import { isErrorKeyIn } from "./ErrorList";
import { type FormErrors, getFirstError } from "./errors";
import {
  type DraftResolution,
  useDraftResolution,
} from "./use-draft-resolution";

export type HttpActionFormConfig<V extends { name: string }, S> = {
  /** The saved action, undefined for a new one. Only its first value is read: `onSaved` replaces it. */
  action: HttpAction | undefined;
  /** The definition an action holds as the server stores it: its `http_action` or its `http_action_provider`. */
  getStored: (action: HttpAction) => S | undefined;
  /** What a save, test and resolve send besides the name; undefined while a part doesn't parse, as a JSON body. */
  toDraft: (
    values: V,
    savedValues: V,
    stored: S | undefined,
  ) => HttpActionDraft | undefined;
  getClientErrors: (values: V) => FormErrors;
  /**
   * What the values don't have yet, as tooltips rather than errors, so a new action doesn't open red: `save` keeps it
   * from being saved, and `test` from being tested or resolved.
   */
  getMissing: (values: V) => { save?: string; test?: string };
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
  toDraft,
  getClientErrors,
  getMissing,
  resolveUnchanged = false,
}: HttpActionFormConfig<V, S>): HttpActionFormState<V> {
  const { values, initialValues, resetForm } = useFormikContext<V>();
  const [saved, setSaved] = useState(() => ({
    values: initialValues,
    stored: action !== undefined ? getStored(action) : undefined,
  }));
  const [refusal, setRefusal] = useState<{
    errors: FormErrors;
    /** The resolve errors when the save was refused: once they're replaced, a newer check has answered. */
    base: FormErrors;
    /** The name the save sent, which no resolve checks. */
    name: string;
  }>();

  const draft = useEqualValue(toDraft(values, saved.values, saved.stored));
  const savedDraft = useMemo(
    () => toDraft(saved.values, saved.values, saved.stored),
    [toDraft, saved],
  );
  const clientErrors = useMemo(
    () => getClientErrors(values),
    [getClientErrors, values],
  );
  const missing = getMissing(values);
  const isDraftChanged = !_.isEqual(draft, savedDraft);
  const blocker =
    missing.test ?? getFirstError(withoutNameErrors(clientErrors));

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
      missing.save ??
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
      setSaved({ values: submittedValues, stored: getStored(savedAction) });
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
