import { renderWithProviders, screen } from "__support__/ui";

import {
  type HttpActionParameterFields,
  type HttpParameterValue,
  ParameterValueField,
} from "./index";

type SetupOpts = {
  parameter: Pick<HttpActionParameterFields, "type" | "values" | "items">;
  value?: HttpParameterValue;
  maxLength?: number;
};

function setup({ parameter, value, maxLength }: SetupOpts) {
  renderWithProviders(
    <ParameterValueField
      parameter={parameter}
      value={value}
      label="Due"
      maxLength={maxLength}
      onChange={jest.fn<void, [HttpParameterValue | undefined]>()}
    />,
  );
}

describe("ParameterValueField", () => {
  it("picks a date natively", () => {
    setup({ parameter: { type: "date" }, value: "2026-01-31" });
    const input = screen.getByLabelText("Due");
    expect(input).toHaveAttribute("type", "date");
    expect(input).toHaveValue("2026-01-31");
  });

  it("says an empty list is empty", () => {
    setup({
      parameter: { type: "list", items: { type: "integer" } },
      value: [],
    });
    expect(screen.getByPlaceholderText("Empty list")).toBeEnabled();
  });

  it("shows a date and time with a zone offset", () => {
    setup({ parameter: { type: "datetime" }, value: "2026-01-01T10:00:00Z" });
    expect(screen.getByLabelText("Due")).toHaveValue("2026-01-01T10:00:00Z");
  });

  it.each([
    { maxLength: 256, tagName: "TEXTAREA" },
    { maxLength: 255, tagName: "INPUT" },
  ])(
    "types a string of up to $maxLength characters in an $tagName",
    ({ maxLength, tagName }) => {
      setup({ parameter: { type: "string" }, maxLength });
      expect(screen.getByLabelText("Due").tagName).toBe(tagName);
    },
  );
});
