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

/** The props of a field over an input with props `P`: `name` in place of the value, setter and error, which it sets. */
export type FieldInputProps<
  P,
  ValueProp extends string = "value",
> = FieldProps & Omit<P, ValueProp | "onChange" | "error">;

type InputState = { required?: boolean; disabled?: boolean };

/**
 * The field at `name` as [[useHttpActionField]] binds it, and the props of its input: the rest of `props`, its error,
 * and disabled while the form is read-only. With `keepBlank`, by default for a `required` field, whose key can't be
 * absent, a blank value is written as given.
 */
export function useFieldInput<T, P extends FieldProps & InputState>(
  { name, errorKey, required, disabled, ...props }: P,
  keepBlank = required,
) {
  const { value, setValue, error, readOnly } = useHttpActionField<T>(name, {
    errorKey,
    keepBlank,
  });
  const inputProps = {
    ...props,
    required,
    error,
    disabled: readOnly || disabled,
  };
  return { value, setValue, inputProps };
}

export function TextField(props: FieldInputProps<TextInputProps>) {
  const { value, setValue, inputProps } = useFieldInput<string, typeof props>(
    props,
  );
  return (
    <TextInput
      {...inputProps}
      value={value ?? ""}
      onChange={(event) => setValue(event.target.value)}
    />
  );
}

/** Keeps half-typed text, which is NaN until it's a number: see [[OptionalNumberInput]]. */
export function NumberField(props: FieldInputProps<OptionalNumberInputProps>) {
  const { value, setValue, inputProps } = useFieldInput<number, typeof props>(
    props,
  );
  return (
    <OptionalNumberInput {...inputProps} value={value} onChange={setValue} />
  );
}

export function SelectField(props: FieldInputProps<SelectProps>) {
  const { value, setValue, inputProps } = useFieldInput<string, typeof props>(
    props,
  );
  return (
    <Select
      {...inputProps}
      value={value ?? null}
      onChange={(option) => setValue(option ?? undefined)}
    />
  );
}

export function SwitchField(props: FieldInputProps<SwitchProps, "checked">) {
  const { value, setValue, inputProps } = useFieldInput<boolean, typeof props>(
    props,
  );
  return (
    <Switch
      {...inputProps}
      checked={value ?? false}
      onChange={(event) => setValue(event.currentTarget.checked)}
    />
  );
}

type TagsFieldProps<T extends string | number> =
  FieldInputProps<TagsInputProps> & {
    /** The value a tag's text stands for, such as a status code; undefined refuses the text. Without it, the text. */
    parse?: (text: string) => T | undefined;
  };

export function TagsField<T extends string | number = string>({
  parse,
  ...props
}: TagsFieldProps<T>) {
  const { value, setValue, inputProps } = useFieldInput<
    (string | number)[],
    typeof props
  >(props);
  const handleChange = (texts: string[]) =>
    setValue(
      texts.flatMap((text) => {
        const tag = parse !== undefined ? parse(text) : text;
        return tag !== undefined ? [tag] : [];
      }),
    );
  return (
    <TagsInput
      {...inputProps}
      value={(value ?? []).map(String)}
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
