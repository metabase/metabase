import type { Extension } from "@codemirror/state";
import { EditorView } from "@codemirror/view";
import { useMemo } from "react";

import { CodeEditor } from "metabase/common/components/CodeEditor";
import {
  Card,
  Select,
  type SelectProps,
  Stack,
  Switch,
  type SwitchProps,
  TagsInput,
  type TagsInputProps,
  Text,
  TextInput,
  type TextInputProps,
} from "metabase/ui";

import { useHttpActionField } from "./HttpActionFormFields";
import {
  OptionalNumberInput,
  type OptionalNumberInputProps,
} from "./OptionalNumberInput";

/** `name` is the field's Formik path, and `errorKey` where its error is when that isn't `name`. */
type FieldProps = {
  name: string;
  errorKey?: string;
};

type FieldInputProps<P, ValueProp extends string = "value"> = FieldProps &
  Omit<P, ValueProp | "onChange" | "error">;

type FieldInputOptions = {
  errorKey?: string;
  required?: boolean;
  disabled?: boolean;
};

/**
 * The field at `name` as [[useHttpActionField]] binds it, and the props that bind its input: its error, and disabled
 * while the form is read-only. A `required` field keeps a blank value, as its key can't be absent.
 */
function useFieldInput<T>(
  name: string,
  { errorKey, required, disabled }: FieldInputOptions,
) {
  const { value, setValue, error, readOnly } = useHttpActionField<T>(name, {
    errorKey,
    keepBlank: required,
  });
  return {
    value,
    setValue,
    boundProps: { required, error, disabled: readOnly || disabled },
  };
}

export function TextField({
  name,
  errorKey,
  required,
  disabled,
  ...inputProps
}: FieldInputProps<TextInputProps>) {
  const field = useFieldInput<string>(name, { errorKey, required, disabled });
  return (
    <TextInput
      {...inputProps}
      {...field.boundProps}
      value={field.value ?? ""}
      onChange={(event) => field.setValue(event.target.value)}
    />
  );
}

/** Keeps half-typed text, which is NaN until it's a number: see [[OptionalNumberInput]]. */
export function NumberField({
  name,
  errorKey,
  required,
  disabled,
  ...inputProps
}: FieldInputProps<OptionalNumberInputProps>) {
  const field = useFieldInput<number>(name, { errorKey, required, disabled });
  return (
    <OptionalNumberInput
      {...inputProps}
      {...field.boundProps}
      value={field.value}
      onChange={field.setValue}
    />
  );
}

export function SelectField({
  name,
  errorKey,
  required,
  disabled,
  ...inputProps
}: FieldInputProps<SelectProps>) {
  const field = useFieldInput<string>(name, { errorKey, required, disabled });
  return (
    <Select
      {...inputProps}
      {...field.boundProps}
      value={field.value ?? null}
      onChange={(option) => field.setValue(option ?? undefined)}
    />
  );
}

export function SwitchField({
  name,
  errorKey,
  required,
  disabled,
  ...inputProps
}: FieldInputProps<SwitchProps, "checked">) {
  const field = useFieldInput<boolean>(name, { errorKey, required, disabled });
  return (
    <Switch
      {...inputProps}
      {...field.boundProps}
      checked={field.value ?? false}
      onChange={(event) => field.setValue(event.currentTarget.checked)}
    />
  );
}

type TagsFieldProps<T extends string | number> =
  FieldInputProps<TagsInputProps> & {
    /** The value a tag's text stands for, such as a status code; undefined refuses the text. Without it, the text. */
    parse?: (text: string) => T | undefined;
  };

export function TagsField<T extends string | number = string>({
  name,
  errorKey,
  required,
  disabled,
  parse,
  ...inputProps
}: TagsFieldProps<T>) {
  const field = useFieldInput<(string | number)[]>(name, {
    errorKey,
    required,
    disabled,
  });
  const handleChange = (texts: string[]) =>
    field.setValue(
      texts.flatMap((text) => {
        const tag = parse !== undefined ? parse(text) : text;
        return tag !== undefined ? [tag] : [];
      }),
    );
  return (
    <TagsInput
      {...inputProps}
      {...field.boundProps}
      value={(field.value ?? []).map(String)}
      onChange={handleChange}
    />
  );
}

type CodeFieldProps = FieldProps & {
  /** The editor's accessible name. */
  label: string;
  /** GraphQL and text aren't highlighted. */
  language: "json" | "graphql" | "text";
  placeholder?: string;
  /** More editor extensions, such as a completion source: the same array on each render, or the editor is reset. */
  extensions?: Extension[];
};

const NO_EXTENSIONS: Extension[] = [];

/** A code editor of text that is always there, so a cleared one holds `""`; its error is under it. */
export function CodeField({
  name,
  errorKey,
  label,
  language,
  placeholder,
  extensions = NO_EXTENSIONS,
}: CodeFieldProps) {
  const { value, setValue, error, readOnly } = useHttpActionField<string>(
    name,
    { errorKey, keepBlank: true },
  );
  const editorExtensions = useMemo(
    () => [
      EditorView.theme({ "&": { minHeight: "8rem" } }),
      EditorView.contentAttributes.of({ "aria-label": label }),
      ...extensions,
    ],
    [label, extensions],
  );
  return (
    <Stack gap="xs">
      <Card p={0} shadow="none" withBorder>
        <CodeEditor
          value={value ?? ""}
          // the content attribute labels the editable element, this one the editor as a whole
          aria-label={label}
          placeholder={placeholder}
          language={language === "json" ? "json" : undefined}
          extensions={editorExtensions}
          readOnly={readOnly}
          onChange={setValue}
        />
      </Card>
      {error !== undefined && <Text c="feedback-negative">{error}</Text>}
    </Stack>
  );
}
