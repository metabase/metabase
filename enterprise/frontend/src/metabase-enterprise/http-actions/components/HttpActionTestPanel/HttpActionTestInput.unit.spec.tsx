import { renderWithProviders, screen } from "__support__/ui";
import type { HttpActionParameter } from "metabase-types/api";

import type { HttpParameterValue } from "../../utils";

import { HttpActionTestInput } from "./HttpActionTestInput";

type SetupOpts = {
  parameter: HttpActionParameter;
  value?: HttpParameterValue;
};

function setup({ parameter, value }: SetupOpts) {
  renderWithProviders(
    <HttpActionTestInput
      parameter={parameter}
      value={value}
      onChange={jest.fn<void, [HttpParameterValue | undefined]>()}
    />,
  );
}

describe("HttpActionTestInput", () => {
  it.each([
    { type: "date", value: "2026-01-31", inputType: "date" },
    { type: "datetime", value: "2026-01-01T10:00:00Z", inputType: "text" },
  ] as const)(
    "shows a $type in an input of type $inputType",
    ({ type, value, inputType }) => {
      setup({ parameter: { slug: "due", name: "Due", type }, value });
      const input = screen.getByLabelText("Due");
      expect(input).toHaveProperty("type", inputType);
      expect(input).toHaveValue(value);
    },
  );

  it("says an empty list is empty", () => {
    setup({
      parameter: {
        slug: "due",
        name: "Due",
        type: "list",
        items: { type: "integer" },
      },
      value: [],
    });
    expect(screen.getByPlaceholderText("Empty list")).toBeEnabled();
  });

  it.each([
    { maxLength: 256, tagName: "TEXTAREA" },
    { maxLength: 255, tagName: "INPUT" },
  ])(
    "types a string of up to $maxLength characters in an $tagName",
    ({ maxLength, tagName }) => {
      setup({
        parameter: {
          slug: "due",
          name: "Due",
          type: "string",
          max_length: maxLength,
        },
      });
      expect(screen.getByLabelText("Due").tagName).toBe(tagName);
    },
  );
});
