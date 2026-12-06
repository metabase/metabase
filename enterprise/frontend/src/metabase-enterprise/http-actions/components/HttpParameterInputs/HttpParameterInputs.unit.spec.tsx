import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { getFormValues, renderFormFields } from "../HttpActionForm/tests/setup";

import {
  FormParameterValueField,
  type HttpParameterLimits,
  ParameterLimitInputs,
} from "./index";

describe("FormParameterValueField", () => {
  it("writes false and an empty list as values, and removes a value once cleared", async () => {
    renderFormFields(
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
      { initialValues: { config: { team: "sales" } } },
    );

    await userEvent.click(screen.getByLabelText("Notify"));
    await userEvent.click(await screen.findByRole("option", { name: "False" }));
    await userEvent.click(
      screen.getByRole("checkbox", { name: "Default to an empty list" }),
    );
    await userEvent.clear(screen.getByLabelText("Team"));

    expect(getFormValues()).toEqual({
      config: { notify: false },
      parameters: { tags: { default: [] } },
    });
  });

  it("picks a stored date natively", () => {
    renderFormFields(
      <FormParameterValueField
        name="due"
        parameter={{ type: "date" }}
        label="Due"
      />,
      { initialValues: { due: "2026-01-31" } },
    );
    const input = screen.getByLabelText("Due");
    expect(input).toHaveAttribute("type", "date");
    expect(input).toHaveValue("2026-01-31");
  });

  it("shows a stored date and time with a zone offset, and says how to write one, and a list's date", () => {
    renderFormFields(
      <>
        <FormParameterValueField
          name="due"
          parameter={{ type: "datetime" }}
          label="Due"
        />
        <FormParameterValueField
          name="days"
          parameter={{ type: "list", items: { type: "date" } }}
          label="Days"
        />
      </>,
      { initialValues: { due: "2026-01-01T10:00:00Z" } },
    );
    const input = screen.getByLabelText("Due");
    expect(input).toHaveValue("2026-01-01T10:00:00Z");
    expect(input).toHaveAccessibleDescription(
      "As an ISO 8601 date and time: 2026-01-31T09:00:00.",
    );
    expect(
      screen.getByRole("textbox", { name: "Days" }),
    ).toHaveAccessibleDescription("As an ISO 8601 date: 2026-01-31.");
  });

  it.each([
    { maxLength: 256, tagName: "TEXTAREA" },
    { maxLength: 255, tagName: "INPUT" },
  ])(
    "types a string of up to $maxLength characters in an $tagName",
    ({ maxLength, tagName }) => {
      renderFormFields(
        <FormParameterValueField
          name="note"
          parameter={{ type: "string" }}
          label="Note"
          maxLength={maxLength}
        />,
        { initialValues: {} },
      );
      expect(screen.getByLabelText("Note").tagName).toBe(tagName);
    },
  );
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
        errorKey="limits"
        onChange={jest.fn<void, [HttpParameterLimits]>()}
      />,
    );
    expect(screen.queryAllByRole("textbox")).toHaveLength(labels.length);
    labels.forEach((label) =>
      expect(screen.getByLabelText(label)).toBeInTheDocument(),
    );
  });
});
