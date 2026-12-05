import { useField } from "formik";
import { type ReactNode, createContext, useContext, useMemo } from "react";

import type { FormErrors } from "./errors";

type FormFieldsContextValue = {
  errors: FormErrors;
  readOnly: boolean;
};

const FormFieldsContext = createContext<FormFieldsContextValue>({
  errors: {},
  readOnly: false,
});

// a row is converted back as a whole, so its fields keep the blank value they're given
const ROW_PATH = /\[\d+\]/;

type HttpActionFormFieldsProps = {
  /** The client checks and the server's answer in one map, which the fields read by key. */
  errors: FormErrors;
  readOnly: boolean;
  children: ReactNode;
};

/** Gives the fields under it the form's errors, and whether they are read-only. Formik's own errors aren't used. */
export function HttpActionFormFields({
  errors,
  readOnly,
  children,
}: HttpActionFormFieldsProps) {
  const value = useMemo(() => ({ errors, readOnly }), [errors, readOnly]);
  return (
    <FormFieldsContext.Provider value={value}>
      {children}
    </FormFieldsContext.Provider>
  );
}

export function useFormErrors(): FormErrors {
  return useContext(FormFieldsContext).errors;
}

export function useFieldError(key: string): string | undefined {
  return useFormErrors()[key];
}

export function useFormReadOnly(): boolean {
  return useContext(FormFieldsContext).readOnly;
}

export type HttpActionFieldOptions = {
  /** Where its error is, when that isn't `name`. */
  errorKey?: string;
  /**
   * Writes a blank value as given: for a key that can't be absent, as a URL's can't, or a value whose blank means
   * something, as a `false` default does.
   */
  keepBlank?: boolean;
};

/**
 * The Formik field at `name`, its error, and whether the form is read-only.
 *
 * `setValue` with a blank value (undefined, null, `""`, `false` or `[]`) writes the field's initial value when that was
 * blank too, and otherwise undefined, which removes the key. So a switch turned back or text cleared gives the part as
 * it's stored, absent or an explicit `false`, and doesn't count as a change. With `keepBlank`, and in a row (`[i]` in
 * its name), the blank value is written as given.
 */
export function useHttpActionField<T>(
  name: string,
  { errorKey, keepBlank = false }: HttpActionFieldOptions = {},
) {
  const [{ value }, { initialValue }, { setValue }] = useField<T | undefined>(
    name,
  );
  const error = useFieldError(errorKey ?? name);
  const readOnly = useFormReadOnly();
  const isWrittenAsGiven = keepBlank || ROW_PATH.test(name);

  return {
    value,
    setValue: (nextValue: T | undefined) =>
      setValue(
        isWrittenAsGiven || !isBlank(nextValue)
          ? nextValue
          : getBlankValue(initialValue),
      ),
    error,
    readOnly,
  };
}

/** The rows of the list at `name`, empty while it has none, and adding and removing one. */
export function useRows<Row>(name: string) {
  const [{ value }, , { setValue }] = useField<Row[] | undefined>(name);
  const rows = value ?? [];

  return {
    rows,
    add: (row: Row) => setValue([...rows, row]),
    remove: (index: number) =>
      setValue(rows.filter((_row, rowIndex) => rowIndex !== index)),
  };
}

function getBlankValue<T>(initialValue: T | undefined): T | undefined {
  return isBlank(initialValue) ? initialValue : undefined;
}

function isBlank(value: unknown): boolean {
  return (
    value === undefined ||
    value === null ||
    value === "" ||
    value === false ||
    (Array.isArray(value) && value.length === 0)
  );
}
