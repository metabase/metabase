import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useFormikContext } from "formik";
import type { ReactNode } from "react";

import { setupResolveHttpActionEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { delay } from "__support__/utils";
import { FormProvider } from "metabase/forms";
import { defer } from "metabase/utils/promise";
import type {
  HttpAction,
  HttpActionDefinition,
  HttpActionDraft,
} from "metabase-types/api";
import { createMockHttpRequestAction } from "metabase-types/api/mocks";

import {
  ErrorList,
  type FormErrors,
  HttpActionFormFields,
  SwitchField,
  TagsField,
  TextField,
  getErrorMessages,
  getNotNumberErrors,
  getSaveErrors,
  useHttpActionFormState,
  useRows,
} from "./index";

// longer than the pause in edits before a draft is resolved
const RESOLVE_WAIT_MS = 500;

describe("getErrorMessages", () => {
  const errors: FormErrors = {
    "http_action.parameters[0]": "A hidden parameter needs a default.",
    "http_action.parameters[0].min_items": "Enter at least 1.",
    "http_action.parameters[0].default":
      "Item 2: This value must be an integer.",
    "http_action.parameters[0].values[1]": "should be a string",
    "http_action.request.headers": "Each header needs its own name.",
    "http_action.request.headers[1]": "This row needs a name.",
    "http_action.request.headers.X-Token": "This header can't be sent.",
  };

  it.each([
    {
      title: "a key with the keys under it",
      prefix: "http_action.parameters[0]",
      options: {},
      messages: [
        "A hidden parameter needs a default.",
        "Enter at least 1.",
        "Item 2: This value must be an integer.",
        "should be a string",
      ],
    },
    {
      title: "without the keys its fields show, but with the keys under them",
      prefix: "http_action.parameters[0]",
      options: {
        fieldKeys: [
          "http_action.parameters[0].default",
          "http_action.parameters[0].values",
        ],
      },
      messages: [
        "A hidden parameter needs a default.",
        "Enter at least 1.",
        "should be a string",
      ],
    },
    {
      title: "without the keys other sections show, and the keys under them",
      prefix: "http_action.parameters[0]",
      options: { except: ["http_action.parameters[0].values"] },
      messages: [
        "A hidden parameter needs a default.",
        "Enter at least 1.",
        "Item 2: This value must be an integer.",
      ],
    },
    {
      title: "without the rows, which show their own",
      prefix: "http_action.request.headers",
      options: { withRows: false },
      messages: [
        "Each header needs its own name.",
        "This header can't be sent.",
      ],
    },
    {
      title: "every key under the empty prefix",
      prefix: "",
      options: { except: ["http_action.parameters"] },
      messages: [
        "Each header needs its own name.",
        "This row needs a name.",
        "This header can't be sent.",
      ],
    },
    {
      title: "nothing for a prefix that only starts a key's text",
      prefix: "http_action.request.header",
      options: {},
      messages: [],
    },
  ])("lists $title", ({ prefix, options, messages }) => {
    expect(getErrorMessages(errors, prefix, options)).toEqual(messages);
  });
});

describe("getNotNumberErrors", () => {
  it("marks each NaN at its path", () => {
    const value = {
      config: { team_id: NaN, team_name: "Sales" },
      parameters: [{ min: NaN, max: 5 }, { items: { max: NaN } }],
    };
    expect(getNotNumberErrors(value, "http_action_provider")).toEqual({
      "http_action_provider.config.team_id": "Enter a number.",
      "http_action_provider.parameters[0].min": "Enter a number.",
      "http_action_provider.parameters[1].items.max": "Enter a number.",
    });
    expect(getNotNumberErrors({ deal_id: NaN }, "")).toEqual({
      deal_id: "Enter a number.",
    });
  });
});

describe("getSaveErrors", () => {
  it("takes the messages of a refusal's errors map", () => {
    const error = {
      status: 400,
      data: { errors: { "http_action.request.url": "Bad URL.", other: 1 } },
    };
    expect(getSaveErrors(error)).toEqual({
      "http_action.request.url": "Bad URL.",
    });
    expect(getSaveErrors(new Error("offline"))).toEqual({});
  });
});

type FieldValues = {
  url: string;
  error_message?: string;
  sign_identity?: boolean;
  success_status?: number[];
  headers: { name: string; value: string }[];
};

type SetupFieldsOpts = {
  initialValues: FieldValues;
  errors?: FormErrors;
  readOnly?: boolean;
};

function setupFields({
  initialValues,
  errors = {},
  readOnly = false,
}: SetupFieldsOpts) {
  renderWithProviders(
    <FormProvider initialValues={initialValues} onSubmit={jest.fn()}>
      <HttpActionFormFields errors={errors} readOnly={readOnly}>
        <TextField name="url" aria-label="URL" required />
        <TextField name="error_message" aria-label="Error message" />
        <SwitchField name="sign_identity" label="Send the user's identity" />
        <TagsField<number>
          name="success_status"
          aria-label="Success statuses"
          parse={parseStatus}
        />
        <HeaderRows />
        <ValuesProbe />
      </HttpActionFormFields>
    </FormProvider>,
  );
}

function HeaderRows() {
  const { rows, add, remove } = useRows<{ name: string; value: string }>(
    "headers",
  );
  return (
    <>
      {rows.map((_row, index) => (
        <TextField
          key={index}
          name={`headers[${index}].value`}
          errorKey={`request.headers.${index}`}
          aria-label={`Header value ${index}`}
        />
      ))}
      <button onClick={() => add({ name: "", value: "" })}>Add header</button>
      <button onClick={() => remove(0)}>Remove the first header</button>
    </>
  );
}

function ValuesProbe() {
  const { values } = useFormikContext<FieldValues>();
  return <output data-testid="values">{JSON.stringify(values)}</output>;
}

function getValues(): unknown {
  return JSON.parse(screen.getByTestId("values").textContent ?? "null");
}

function parseStatus(text: string): number | undefined {
  const status = Number(text);
  return Number.isInteger(status) && status >= 100 && status <= 599
    ? status
    : undefined;
}

describe("fields", () => {
  it.each([
    { stored: { sign_identity: false }, title: "an explicit false" },
    { stored: {}, title: "no key" },
  ])(
    "gives the stored state, $title, when a switch is turned back",
    async ({ stored }) => {
      setupFields({ initialValues: { url: "", headers: [], ...stored } });

      const toggle = screen.getByRole("switch", {
        name: "Send the user's identity",
      });
      await userEvent.click(toggle);
      expect(getValues()).toMatchObject({ sign_identity: true });
      await userEvent.click(toggle);

      expect(getValues()).toEqual({ url: "", headers: [], ...stored });
    },
  );

  it("removes a key whose text is cleared, but keeps empty text for a required field and in a row", async () => {
    setupFields({
      initialValues: {
        url: "https://example.com",
        error_message: "errors[0].message",
        headers: [{ name: "Accept", value: "text/plain" }],
      },
    });

    await userEvent.clear(screen.getByLabelText("Error message"));
    await userEvent.clear(screen.getByLabelText("URL"));
    await userEvent.clear(screen.getByLabelText("Header value 0"));

    expect(getValues()).toEqual({
      url: "",
      headers: [{ name: "Accept", value: "" }],
    });
  });

  it("parses tags, refuses text that isn't one, and removes the key once the last goes", async () => {
    setupFields({ initialValues: { url: "", headers: [] } });

    const input = screen.getByRole("textbox", { name: "Success statuses" });
    await userEvent.type(input, "201{enter}created{enter}");
    expect(getValues()).toMatchObject({ success_status: [201] });

    await userEvent.type(input, "{backspace}{backspace}");
    expect(getValues()).toEqual({ url: "", headers: [] });
  });

  it("adds and removes rows", async () => {
    setupFields({
      initialValues: { url: "", headers: [{ name: "Accept", value: "*/*" }] },
    });

    await userEvent.click(screen.getByRole("button", { name: "Add header" }));
    expect(getValues()).toMatchObject({
      headers: [
        { name: "Accept", value: "*/*" },
        { name: "", value: "" },
      ],
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Remove the first header" }),
    );
    expect(getValues()).toMatchObject({ headers: [{ name: "", value: "" }] });
  });

  it("shows a field's error, at its error key when it has one, and disables it while read-only", () => {
    setupFields({
      initialValues: { url: "ftp://x", headers: [{ name: "A", value: "1" }] },
      errors: {
        url: "The scheme must be http or https.",
        "request.headers.0": "This header can't be sent.",
      },
      readOnly: true,
    });

    expect(
      screen.getByText("The scheme must be http or https."),
    ).toBeInTheDocument();
    expect(screen.getByText("This header can't be sent.")).toBeInTheDocument();
    expect(screen.getByLabelText("URL")).toBeDisabled();
    expect(
      screen.getByRole("switch", { name: "Send the user's identity" }),
    ).toBeDisabled();
  });
});

describe("ErrorList", () => {
  it("lists the form's messages under a prefix, or the messages it's given", () => {
    renderWithProviders(
      <HttpActionFormFields
        errors={{ name: "The name is taken.", "http_action.env": "Unused." }}
        readOnly={false}
      >
        <ErrorList prefix="name" />
        <ErrorList messages={["Not placed."]} />
      </HttpActionFormFields>,
    );

    expect(screen.getByText("The name is taken.")).toBeInTheDocument();
    expect(screen.getByText("Not placed.")).toBeInTheDocument();
    expect(screen.queryByText("Unused.")).not.toBeInTheDocument();
  });
});

type StateValues = {
  name: string;
  url: string;
};

const SAVED_ACTION = createMockHttpRequestAction({
  name: "requestDiscount",
  http_action: {
    request: { method: "POST", url: "https://crm.example.com/discounts" },
  },
});

const REFUSED_URL = "https://crm.example.com/refused";
const RESOLVE_REFUSAL = "The server refuses this URL.";
const SAVE_REFUSAL = "The save refused this URL.";

type SetupStateOpts = {
  action?: HttpAction;
  resolveUnchanged?: boolean;
};

function setupState({
  action = SAVED_ACTION,
  resolveUnchanged = false,
}: SetupStateOpts = {}) {
  setupResolveHttpActionEndpoint(resolveDraft);
  const stored = getStored(action);
  const initialValues: StateValues = {
    name: action.name,
    url: stored?.request.url ?? "",
  };
  renderWithProviders(
    <FormProvider initialValues={initialValues} onSubmit={jest.fn()}>
      <FormStateProbe action={action} resolveUnchanged={resolveUnchanged} />
    </FormProvider>,
  );
}

function resolveDraft(draft: HttpActionDraft) {
  const definition = draft.type === "http_action" ? draft.http_action : null;
  if (definition === null || definition.request.url === REFUSED_URL) {
    return {
      status: 400,
      body: { errors: { "http_action.request.url": RESOLVE_REFUSAL } },
    };
  }
  return { http_action: definition, env_defaults: {} };
}

function getStored(action: HttpAction): HttpActionDefinition | undefined {
  return action.type === "http_action" ? action.http_action : undefined;
}

function toDraft(
  values: StateValues,
  _savedValues: StateValues,
  stored: HttpActionDefinition | undefined,
): HttpActionDraft {
  return {
    type: "http_action",
    http_action: { ...stored, request: { method: "POST", url: values.url } },
  };
}

function getClientErrors({ name, url }: StateValues): FormErrors {
  return {
    ...(name.includes(" ") ? { name: "A name has no spaces." } : {}),
    ...(url.includes(" ")
      ? { "http_action.request.url": "A URL has no spaces." }
      : {}),
  };
}

function getMissing({ name, url }: StateValues) {
  const test = url === "" ? "The request needs a URL." : undefined;
  return { save: name === "" ? "The action needs a name." : test, test };
}

function FormStateProbe({
  action,
  resolveUnchanged,
}: {
  action: HttpAction;
  resolveUnchanged: boolean;
}) {
  const { values } = useFormikContext<StateValues>();
  const form = useHttpActionFormState({
    action,
    getStored,
    toDraft,
    getClientErrors,
    getMissing,
    resolveUnchanged,
  });

  return (
    <HttpActionFormFields errors={form.errors} readOnly={false}>
      <TextField name="name" aria-label="Name" required />
      <TextField name="url" aria-label="URL" required />
      <section aria-label="URL errors">
        <ErrorList prefix="http_action.request.url" />
      </section>
      <Probe label="Dirty">{String(form.isDirty)}</Probe>
      <Probe label="Save blocker">{form.saveBlocker}</Probe>
      <Probe label="Test blocker">{form.testBlocker}</Probe>
      <Probe label="Draft">{JSON.stringify(form.draft)}</Probe>
      <Probe label="Resolved">{String(form.resolution.isCurrent)}</Probe>
      <button
        onClick={() =>
          form.onSaveRefused(values, {
            "http_action.request.url": SAVE_REFUSAL,
          })
        }
      >
        Refuse the save
      </button>
      <button
        onClick={() =>
          form.onSaved(
            values,
            createMockHttpRequestAction({
              http_action: {
                secrets: ["crm_token"],
                request: { method: "POST", url: values.url },
              },
            }),
          )
        }
      >
        Save
      </button>
      <button onClick={form.cancel}>Cancel</button>
    </HttpActionFormFields>
  );
}

function Probe({ label, children }: { label: string; children: ReactNode }) {
  return <output aria-label={label}>{children}</output>;
}

function getProbe(label: string) {
  return screen.getByRole("status", { name: label }).textContent;
}

function getUrlErrors() {
  return within(screen.getByRole("region", { name: "URL errors" }));
}

function getResolveCount() {
  return fetchMock.callHistory.calls("action-resolve").length;
}

async function replaceText(label: string, text: string) {
  const input = screen.getByLabelText(label);
  await userEvent.clear(input);
  if (text !== "") {
    await userEvent.type(input, text);
  }
}

describe("useHttpActionFormState", () => {
  it("is dirty while the name or the draft differs from the saved one", async () => {
    setupState();
    expect(getProbe("Dirty")).toBe("false");

    await userEvent.type(screen.getByLabelText("URL"), "/2");
    expect(getProbe("Dirty")).toBe("true");
    await userEvent.type(
      screen.getByLabelText("URL"),
      "{backspace}{backspace}",
    );
    expect(getProbe("Dirty")).toBe("false");

    await userEvent.type(screen.getByLabelText("Name"), "V2");
    expect(getProbe("Dirty")).toBe("true");
  });

  it("resolves a changed draft once edits pause, but not the draft it opens with, nor a name change", async () => {
    setupState();
    await userEvent.type(screen.getByLabelText("Name"), "V2");
    await delay(RESOLVE_WAIT_MS);
    expect(getResolveCount()).toBe(0);

    await replaceText("URL", "https://crm.example.com/v2");

    await waitFor(() => expect(getResolveCount()).toBe(1));
    await delay(RESOLVE_WAIT_MS);
    expect(getResolveCount()).toBe(1);
  });

  it("resolves the draft it opens with when told to", async () => {
    setupState({ resolveUnchanged: true });
    await waitFor(() => expect(getResolveCount()).toBe(1));
  });

  it("doesn't resolve a draft that misses what a test needs, or has a client error that isn't about its name", async () => {
    setupState({ resolveUnchanged: true });
    await waitFor(() => expect(getResolveCount()).toBe(1));

    await replaceText("URL", "");
    expect(getProbe("Test blocker")).toBe("The request needs a URL.");
    await replaceText("URL", "https://crm.example.com/a b");
    expect(getProbe("Test blocker")).toBe("A URL has no spaces.");
    expect(getProbe("Save blocker")).toBe("A URL has no spaces.");
    await delay(RESOLVE_WAIT_MS);
    expect(getResolveCount()).toBe(1);

    await replaceText("URL", "https://crm.example.com/v2");
    await userEvent.type(screen.getByLabelText("Name"), " 2");
    expect(screen.getByRole("alert")).toHaveTextContent(
      "A name has no spaces.",
    );
    expect(getProbe("Save blocker")).toBe("A name has no spaces.");
    expect(getProbe("Test blocker")).toBe("");
    await waitFor(() => expect(getResolveCount()).toBe(2));
  });

  it("shows the last resolve's errors, which block a save and a test", async () => {
    setupState();

    await replaceText("URL", REFUSED_URL);

    expect(
      await getUrlErrors().findByText(RESOLVE_REFUSAL),
    ).toBeInTheDocument();
    expect(getProbe("Save blocker")).toBe(RESOLVE_REFUSAL);
    expect(getProbe("Test blocker")).toBe(RESOLVE_REFUSAL);
  });

  it("shows a refused save's errors, without blocking a save, until the next resolve answers", async () => {
    setupState();
    await replaceText("URL", "https://crm.example.com/v2");
    await waitFor(() => expect(getProbe("Resolved")).toBe("true"));

    await userEvent.click(
      screen.getByRole("button", { name: "Refuse the save" }),
    );
    expect(getUrlErrors().getByText(SAVE_REFUSAL)).toBeInTheDocument();
    expect(getProbe("Save blocker")).toBe("");

    const answer = defer<ReturnType<typeof resolveDraft>>();
    fetchMock.modifyRoute("action-resolve", { response: () => answer.promise });
    await userEvent.type(screen.getByLabelText("URL"), "/3");
    await waitFor(() => expect(getResolveCount()).toBe(2));
    expect(getUrlErrors().getByText(SAVE_REFUSAL)).toBeInTheDocument();

    answer.resolve(
      resolveDraft({
        type: "http_action",
        http_action: { request: { method: "POST", url: "https://ok" } },
      }),
    );
    await waitFor(() =>
      expect(screen.queryByText(SAVE_REFUSAL)).not.toBeInTheDocument(),
    );
  });

  it("puts back the saved values and drops a refused save's errors on cancel", async () => {
    setupState();
    await replaceText("URL", "https://crm.example.com/v2");
    await userEvent.click(
      screen.getByRole("button", { name: "Refuse the save" }),
    );

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(screen.getByLabelText("URL")).toHaveValue(
      "https://crm.example.com/discounts",
    );
    expect(screen.queryByText(SAVE_REFUSAL)).not.toBeInTheDocument();
    expect(getProbe("Dirty")).toBe("false");
  });

  it("compares the values with what was saved, and keeps what the saved action stores", async () => {
    setupState();
    await replaceText("URL", "https://crm.example.com/v2");
    expect(getProbe("Dirty")).toBe("true");

    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(getProbe("Dirty")).toBe("false");
    expect(JSON.parse(getProbe("Draft") ?? "null")).toEqual({
      type: "http_action",
      http_action: {
        secrets: ["crm_token"],
        request: { method: "POST", url: "https://crm.example.com/v2" },
      },
    });
  });
});
