import { useFormikContext } from "formik";
import type { ReactNode } from "react";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { FormProvider } from "metabase/forms";

import { type FormErrors, HttpActionFormFields } from "..";

type RenderFormFieldsOpts = {
  initialValues: object;
  errors?: FormErrors;
};

/** Renders `fields` in an editable form of `initialValues` with the form's `errors`; [[getFormValues]] reads its values. */
export function renderFormFields(
  fields: ReactNode,
  { initialValues, errors = {} }: RenderFormFieldsOpts,
) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  renderWithProviders(
    <FormProvider initialValues={initialValues} onSubmit={jest.fn()}>
      <HttpActionFormFields errors={errors} readOnly={false}>
        {fields}
        <FormValues />
      </HttpActionFormFields>
    </FormProvider>,
  );
}

function FormValues() {
  const { values } = useFormikContext();
  return <output data-testid="form-values">{JSON.stringify(values)}</output>;
}

export function getFormValues(): unknown {
  return JSON.parse(screen.getByTestId("form-values").textContent ?? "null");
}
