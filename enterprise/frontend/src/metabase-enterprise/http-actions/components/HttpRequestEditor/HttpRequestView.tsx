import { useMemo } from "react";
import _ from "underscore";

import { FormProvider } from "metabase/forms";
import type { HttpActionDefinition } from "metabase-types/api";

import { toFormValues } from "../../hooks/use-http-request-form";
import { type FormErrors, HttpActionFormFields } from "../HttpActionForm";

import { HttpRequestEditor } from "./HttpRequestEditor";

const NO_ERRORS: FormErrors = {};

type HttpRequestViewProps = {
  definition: HttpActionDefinition;
  /** What each env value falls back to while it isn't set, by name, such as a template's API root. */
  envDefaults?: Readonly<Record<string, string>>;
};

/** The request of `definition` as the request editor shows it, read-only, with nothing marked. */
export function HttpRequestView({
  definition,
  envDefaults,
}: HttpRequestViewProps) {
  const initialValues = useMemo(
    () => toFormValues("", definition),
    [definition],
  );
  return (
    <FormProvider
      initialValues={initialValues}
      enableReinitialize
      onSubmit={_.noop}
    >
      <HttpActionFormFields errors={NO_ERRORS} readOnly>
        <HttpRequestEditor envDefaults={envDefaults} />
      </HttpActionFormFields>
    </FormProvider>
  );
}
