import userEvent from "@testing-library/user-event";
import { useFormikContext } from "formik";
import { type ReactNode, useState } from "react";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { FormProvider } from "metabase/forms";

import { type FormErrors, HttpActionFormFields } from "../HttpActionForm";

import {
  FormParameterLimitInputs,
  FormParameterValueField,
  type HttpParameterLimits,
  ParameterLimitInputs,
  type ParameterValue,
  ParameterValueField,
  type ParameterValueFieldProps,
} from "./index";

type SetupValueFieldOpts = Pick<
  ParameterValueFieldProps,
  "parameter" | "withEmptyListCheckbox"
> & {
  value?: ParameterValue;
};

function setupValueField({
  parameter,
  withEmptyListCheckbox,
  value: initialValue,
}: SetupValueFieldOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  const onChange = jest.fn<void, [ParameterValue | undefined]>();

  function ControlledValueField() {
    const [value, setValue] = useState(initialValue);
    return (
      <ParameterValueField
        parameter={parameter}
        value={value}
        label="Default"
        placeholder="No default"
        withEmptyListCheckbox={withEmptyListCheckbox}
        onChange={(nextValue) => {
          setValue(nextValue);
          onChange(nextValue);
        }}
      />
    );
  }

  renderWithProviders(<ControlledValueField />);
  return { onChange };
}

describe("ParameterValueField", () => {
  it("reports the number in a number's text, NaN for text that isn't one, and undefined once cleared", async () => {
    const { onChange } = setupValueField({ parameter: { type: "number" } });
    const input = screen.getByLabelText("Default");

    await userEvent.type(input, "-");
    expect(onChange).toHaveBeenLastCalledWith(NaN);
    await userEvent.type(input, "2.5");
    expect(onChange).toHaveBeenLastCalledWith(-2.5);
    await userEvent.clear(input);
    expect(onChange).toHaveBeenLastCalledWith(undefined);
  });

  it("picks an enum's value from its values", async () => {
    const { onChange } = setupValueField({
      parameter: { type: "enum", values: ["gold", "silver"] },
    });

    await userEvent.click(screen.getByLabelText("Default"));
    await userEvent.click(
      await screen.findByRole("option", { name: "silver" }),
    );

    expect(onChange).toHaveBeenLastCalledWith("silver");
  });

  it("says how to write a date", () => {
    setupValueField({ parameter: { type: "date" } });
    expect(
      screen.getByText("As an ISO 8601 date: 2026-01-31."),
    ).toBeInTheDocument();
  });

  it("keeps a list item that isn't a number of an integer list as its text, and reports undefined once the last goes", async () => {
    const { onChange } = setupValueField({
      parameter: { type: "list", items: { type: "integer" } },
    });
    const input = screen.getByRole("textbox", { name: "Default" });

    await userEvent.type(input, "5{enter}1,5{enter}");
    expect(onChange).toHaveBeenLastCalledWith([5, "1,5"]);

    await userEvent.type(input, "{backspace}{backspace}");
    expect(onChange).toHaveBeenLastCalledWith(undefined);
  });

  it("offers a list default an empty list while it has no items", async () => {
    const { onChange } = setupValueField({
      parameter: { type: "list", items: { type: "string" } },
      withEmptyListCheckbox: true,
    });
    const checkbox = screen.getByRole("checkbox", {
      name: "Default to an empty list",
    });

    await userEvent.click(checkbox);
    expect(onChange).toHaveBeenLastCalledWith([]);
    expect(screen.getByPlaceholderText("Empty list")).toBeInTheDocument();

    await userEvent.type(
      screen.getByRole("textbox", { name: "Default" }),
      "a{enter}",
    );
    expect(onChange).toHaveBeenLastCalledWith(["a"]);
    expect(
      screen.queryByRole("checkbox", { name: "Default to an empty list" }),
    ).not.toBeInTheDocument();
  });
});

type SetupFormOpts = {
  initialValues: object;
  errors?: FormErrors;
  readOnly?: boolean;
};

function setupForm(
  { initialValues, errors = {}, readOnly = false }: SetupFormOpts,
  fields: ReactNode,
) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  renderWithProviders(
    <FormProvider initialValues={initialValues} onSubmit={jest.fn()}>
      <HttpActionFormFields errors={errors} readOnly={readOnly}>
        {fields}
        <ValuesProbe />
      </HttpActionFormFields>
    </FormProvider>,
  );
}

function ValuesProbe() {
  const { values } = useFormikContext();
  return <output data-testid="values">{JSON.stringify(values)}</output>;
}

function getValues(): unknown {
  return JSON.parse(screen.getByTestId("values").textContent ?? "null");
}

describe("FormParameterValueField", () => {
  it("writes false and an empty list as values, and removes a value once cleared", async () => {
    setupForm(
      { initialValues: { config: { team: "sales" } } },
      <>
        <FormParameterValueField
          name="config.team"
          parameter={{ type: "string" }}
          label="Team"
        />
        <FormParameterValueField
          name="config.notify"
          parameter={{ type: "boolean" }}
          label="Notify"
        />
        <FormParameterValueField
          name="parameters.tags.default"
          parameter={{ type: "list", items: { type: "string" } }}
          label="Tags"
          withEmptyListCheckbox
        />
      </>,
    );

    await userEvent.click(screen.getByLabelText("Notify"));
    await userEvent.click(await screen.findByRole("option", { name: "False" }));
    await userEvent.click(
      screen.getByRole("checkbox", { name: "Default to an empty list" }),
    );
    await userEvent.clear(screen.getByLabelText("Team"));

    expect(getValues()).toEqual({
      config: { notify: false },
      parameters: { tags: { default: [] } },
    });
  });

  it("shows its error and is disabled while the form is read-only", () => {
    setupForm(
      {
        initialValues: { config: { team: "sales" } },
        errors: { "http_action_provider.config.team": "Unknown team." },
        readOnly: true,
      },
      <FormParameterValueField
        name="config.team"
        errorKey="http_action_provider.config.team"
        parameter={{ type: "string" }}
        label="Team"
      />,
    );

    expect(screen.getByText("Unknown team.")).toBeInTheDocument();
    expect(screen.getByLabelText("Team")).toBeDisabled();
  });
});

describe("ParameterLimitInputs", () => {
  it.each([
    { type: "integer", labels: ["Minimum", "Maximum"] },
    { type: "string", labels: ["Maximum length"] },
    { type: "list", labels: ["Minimum items", "Maximum items"] },
    { type: "boolean", labels: [] },
  ] as const)("offers the limits of a $type parameter", ({ type, labels }) => {
    renderWithProviders(
      <ParameterLimitInputs
        type={type}
        limits={{}}
        getError={() => undefined}
        onChange={jest.fn<void, [HttpParameterLimits]>()}
      />,
    );
    expect(screen.queryAllByRole("textbox")).toHaveLength(labels.length);
    labels.forEach((label) =>
      expect(screen.getByLabelText(label)).toBeInTheDocument(),
    );
  });
});

describe("FormParameterLimitInputs", () => {
  it("reads, writes and removes the limits under its path, and shows their errors", async () => {
    const name = "parameters.tags.items";
    setupForm(
      {
        initialValues: { parameters: { tags: { items: { max_length: 10 } } } },
        errors: { [`${name}.max_length`]: "Lower the template's 20." },
      },
      <FormParameterLimitInputs name={name} type="string" />,
    );
    const input = screen.getByLabelText("Maximum length");
    expect(input).toHaveValue("10");
    expect(screen.getByText("Lower the template's 20.")).toBeInTheDocument();

    await userEvent.clear(input);
    expect(getValues()).toEqual({ parameters: { tags: { items: {} } } });

    await userEvent.type(input, "5");
    expect(getValues()).toEqual({
      parameters: { tags: { items: { max_length: 5 } } },
    });
  });
});
