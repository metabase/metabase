import fetchMock from "fetch-mock";

import { createMockSettingsState, createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { State } from "metabase/redux/store";
import { setLocalization } from "metabase/utils/i18n";
import { createMockParameter } from "metabase-types/api/mocks";

import FormattedParameterValue, {
  type FormattedParameterValueProps,
} from "./FormattedParameterValue";

type SetupOpts = FormattedParameterValueProps;

function setup({
  parameter,
  value,
  placeholder,
  storeInitialState,
}: SetupOpts & {
  storeInitialState?: Partial<State>;
}) {
  return renderWithProviders(
    <FormattedParameterValue
      parameter={parameter}
      value={value}
      placeholder={placeholder}
    />,
    {
      storeInitialState,
    },
  );
}

describe("FormattedParameterValue", () => {
  afterEach(() => {
    setLocalization({
      headers: {
        language: "en",
        "plural-forms": "nplurals=2; plural=(n != 1);",
      },
      translations: { "": {} },
    });
  });

  it("renders the label of a list source value without connected fields, card or dashboard (metabase#90918)", async () => {
    fetchMock.post("path:/api/dataset/parameter/remapping", [
      "A",
      "Custom Label",
    ]);

    setup({
      value: "A",
      parameter: createMockParameter({
        values_source_type: "static-list",
        values_source_config: {
          values: [["A", "Custom Label"], ["B"]],
        },
      }),
    });

    expect(await screen.findByText("Custom Label")).toBeInTheDocument();
    expect(
      await fetchMock.callHistory
        .lastCall("path:/api/dataset/parameter/remapping")
        ?.request?.json(),
    ).toMatchObject({ field_ids: [], value: "A" });
  });

  it("should render the placeholder with truncation when there is no value", () => {
    setup({
      // Unjustified type cast. FIXME
      value: null as any,
      parameter: createMockParameter(),
      placeholder: "Filter this long column name",
    });

    const text = screen.getByText("Filter this long column name");
    expect(text).toBeInTheDocument();
    // Ellipsified renders a Mantine Text with truncate, which sets data-truncate
    expect(text).toHaveAttribute("data-truncate", "end");
  });

  it("should translate boolean filter value", () => {
    setLocalization({
      headers: {
        language: "fr",
        "plural-forms": "nplurals=2; plural=(n != 1);",
      },
      translations: {
        "": {
          True: {
            msgstr: ["Vrai"],
          },
          False: {
            msgstr: ["Faux"],
          },
        },
      },
    });

    setup({
      value: [false],
      parameter: createMockParameter({
        name: "Boolean",
        slug: "boolean",
        type: "boolean/=",
      }),
      storeInitialState: createMockState({
        settings: createMockSettingsState({ "site-locale": "fr" }),
      }),
    });

    expect(screen.getByText("Faux")).toBeInTheDocument();
  });

  it.each([
    {
      formatting: { date_style: "D MMMM, YYYY", date_abbreviate: false },
      expected: "1 January, 2027",
    },
    {
      formatting: { date_style: "dddd, MMMM D, YYYY", date_abbreviate: false },
      expected: "Friday, January 1, 2027",
    },
    {
      formatting: { date_style: "dddd, MMMM D, YYYY", date_abbreviate: true },
      expected: "Fri, Jan 1, 2027",
    },
    { formatting: undefined, expected: "January 1, 2027" },
  ])(
    "should format a date value with the custom date formatting setting $formatting (metabase#68574)",
    ({ formatting, expected }) => {
      setup({
        value: "2027-01-01",
        parameter: createMockParameter({
          name: "Start",
          slug: "start",
          type: "date/single",
        }),
        storeInitialState: createMockState({
          settings: createMockSettingsState({
            "custom-formatting": { "type/Temporal": formatting },
          }),
        }),
      });

      expect(screen.getByText(expected)).toBeInTheDocument();
    },
  );
});
