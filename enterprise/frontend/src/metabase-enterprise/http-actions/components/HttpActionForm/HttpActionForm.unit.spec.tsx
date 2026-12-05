import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { getFormValues, renderFormFields } from "./tests/setup";

import {
  ErrorList,
  type FormErrors,
  HttpActionFormFields,
  TagsField,
  TextField,
  getErrorMessages,
  getNotNumberErrors,
  getSaveErrors,
} from "./index";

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

function parseStatus(text: string): number | undefined {
  const status = Number(text);
  return Number.isInteger(status) && status >= 100 && status <= 599
    ? status
    : undefined;
}

describe("fields", () => {
  it("removes a key whose text is cleared, but keeps empty text for a required field and in a row", async () => {
    renderFormFields(
      <>
        <TextField name="url" aria-label="URL" required />
        <TextField name="error_message" aria-label="Error message" />
        <TextField name="headers[0].value" aria-label="Header value" />
      </>,
      {
        initialValues: {
          url: "https://example.com",
          error_message: "errors[0].message",
          headers: [{ name: "Accept", value: "text/plain" }],
        },
      },
    );

    await userEvent.clear(screen.getByLabelText("Error message"));
    await userEvent.clear(screen.getByLabelText("URL"));
    await userEvent.clear(screen.getByLabelText("Header value"));

    expect(getFormValues()).toEqual({
      url: "",
      headers: [{ name: "Accept", value: "" }],
    });
  });

  it("parses tags, refuses text that isn't one, and removes the key once the last goes", async () => {
    renderFormFields(
      <TagsField<number>
        name="success_status"
        aria-label="Success statuses"
        parse={parseStatus}
      />,
      { initialValues: {} },
    );

    const input = screen.getByRole("textbox", { name: "Success statuses" });
    await userEvent.type(input, "201{enter}created{enter}");
    expect(getFormValues()).toEqual({ success_status: [201] });

    await userEvent.type(input, "{backspace}{backspace}");
    expect(getFormValues()).toEqual({});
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
