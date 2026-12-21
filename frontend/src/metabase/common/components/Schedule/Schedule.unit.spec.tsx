import { within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";

import { screen } from "__support__/ui";
import { cronToBuilderValue } from "metabase/common/components/Schedule/cron";
import type { ScheduleComponentType } from "metabase/common/components/Schedule/strings";
import {
  getDefaultsWithoutHour,
  setup,
} from "metabase/common/components/Schedule/test-utils";
import { setLocalization } from "metabase/utils/i18n";
import { checkNotNull } from "metabase/utils/types";

const scheduleFromCron = (cronString: string) =>
  checkNotNull(cronToBuilderValue(cronString));

const getInputValues = () => {
  const inputs = [
    ...screen.queryAllByRole("combobox"),
    ...screen.queryAllByRole("textbox"),
  ].sort((a, b) =>
    a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING ? -1 : 1,
  );
  return inputs.map((input) => input.getAttribute("value"));
};

const expectAmPmToBe = (label: string) =>
  expect(
    within(screen.getByTestId("select-am-pm")).getByRole("radio", {
      name: label,
    }),
  ).toBeChecked();

describe("Schedule", () => {
  it("shows time when schedule is daily", () => {
    setup({ value: scheduleFromCron("0 0 8 * * ? *") });
    expect(getInputValues()).toEqual(["daily", "8:00"]);
  });

  it("shows minutes schedule is hourly and minutesOnHourPicker is true", () => {
    setup({
      value: scheduleFromCron("0 0 * * * ? *"),
      minutesOnHourPicker: true,
    });
    expect(getInputValues()).toEqual(["hourly", "0"]);
    expect(screen.getByText("minutes past the hour")).toBeInTheDocument();
  });

  it("shows day and time when schedule is weekly", () => {
    setup({
      value: scheduleFromCron("0 0 8 ? * 2 *"),
    });
    expect(getInputValues()).toEqual(["weekly", "Monday", "8:00"]);
  });

  it("shows first/last/mid value, day, and time when schedule is monthly", async () => {
    setup({
      value: scheduleFromCron("0 0 8 ? * 2#1 *"),
    });
    expect(getInputValues()).toEqual(["monthly", "first", "Monday", "8:00"]);
  });

  it("shows 10 minutes by default for every_n_minutes schedule", () => {
    setup({
      value: scheduleFromCron("0 0/10 * * * ? *"),
    });
    expect(getInputValues()).toEqual(["by the minute", "10"]);
    expect(screen.getByText("minutes")).toBeInTheDocument();
  });

  it("shows proper single noun for every_n_minutes schedule", () => {
    setup({
      value: scheduleFromCron("0 0/1 * * * ? *"),
    });
    expect(getInputValues()).toEqual(["by the minute", "1"]);
    expect(screen.getByText("minute")).toBeInTheDocument();
  });

  it("shows proper plural noun for every_n_minutes schedule", () => {
    setup({
      value: scheduleFromCron("0 0/5 * * * ? *"),
    });
    expect(getInputValues()).toEqual(["by the minute", "5"]);
    expect(screen.getByText("minutes")).toBeInTheDocument();
  });

  it("does not allow 0 minutes option for every_n_minutes schedule", async () => {
    setup({
      value: scheduleFromCron("0 0/10 * * * ? *"),
    });

    const minuteInput = screen.getByTestId("select-minute");
    expect(minuteInput).toBeInTheDocument();

    await userEvent.click(minuteInput);

    const listbox = await screen.findByRole("listbox");
    expect(listbox).toBeInTheDocument();

    const options = within(listbox).getAllByRole("option");
    const optionValues = options.map((option) => option.getAttribute("value"));

    expect(optionValues).not.toContain("0");
    expect(Math.min(...optionValues.map(Number))).toBe(1);
  });

  it("presents 0,1,2,3,4,5,6,10,15,20,30 for every_n_minutes schedule", async () => {
    setup({
      value: scheduleFromCron("0 0/10 * * * ? *"),
    });

    const minuteInput = screen.getByTestId("select-minute");
    expect(minuteInput).toBeInTheDocument();

    await userEvent.click(minuteInput);

    const listbox = await screen.findByRole("listbox");
    expect(listbox).toBeInTheDocument();

    const options = within(listbox).getAllByRole("option");
    const optionValues = options.map((option) => option.getAttribute("value"));

    expect(optionValues.join(",")).toEqual("1,2,3,4,5,6,10,15,20,30");
  });

  it("shows custom cron input", () => {
    setup({ value: { schedule_type: "cron", cron: "0 0/5 * * * ? *" } });
    expect(getInputValues()).toEqual(["custom", "0/5 * * * ?"]);
  });

  it("disables schedule controls when disabled is true", () => {
    setup({
      value: scheduleFromCron("0 0 8 * * ? *"),
      disabled: true,
    });

    expect(screen.getByTestId("select-frequency")).toBeDisabled();
    expect(screen.getByTestId("select-time")).toBeDisabled();
    within(screen.getByTestId("select-am-pm"))
      .getAllByRole("radio")
      .forEach((radio) => expect(radio).toBeDisabled());
  });

  it("disables hourly minute, weekly, monthly, every_n_minutes, and custom cron inputs when disabled is true", async () => {
    const cases: {
      value: Parameters<typeof setup>[0]["value"];
      minutesOnHourPicker?: boolean;
      testIds: string[];
    }[] = [
      {
        value: scheduleFromCron("0 15 * * * ? *"),
        minutesOnHourPicker: true,
        testIds: ["select-frequency", "select-minute"],
      },
      {
        value: scheduleFromCron("0 0 8 ? * 2 *"),
        testIds: ["select-frequency", "select-weekday", "select-time"],
      },
      {
        value: scheduleFromCron("0 0 8 ? * 2#1 *"),
        testIds: [
          "select-frequency",
          "select-frame",
          "select-weekday-of-month",
          "select-time",
        ],
      },
      {
        value: scheduleFromCron("0 0/10 * * * ? *"),
        testIds: ["select-frequency", "select-minute"],
      },
    ];

    for (const { value, minutesOnHourPicker, testIds } of cases) {
      const { unmount, onScheduleChange } = setup({
        value,
        minutesOnHourPicker,
        disabled: true,
      });

      for (const testId of testIds) {
        expect(screen.getByTestId(testId)).toBeDisabled();
      }
      await userEvent.click(screen.getByTestId("select-frequency"));
      expect(onScheduleChange).not.toHaveBeenCalled();
      unmount();
    }

    const { onScheduleChange } = setup({
      value: { schedule_type: "cron", cron: "0 0/5 * * * ? *" },
      disabled: true,
    });
    expect(screen.getByTestId("select-frequency")).toBeDisabled();
    expect(screen.getByRole("textbox")).toBeDisabled();
    await userEvent.click(screen.getByTestId("select-frequency"));
    expect(onScheduleChange).not.toHaveBeenCalled();
  });

  describe("rendered fields per frequency", () => {
    const ALL_SCHEDULE_FIELD_LABELS = [
      "Frequency",
      "First, 15th, or last of the month",
      "Day of the week",
      "Day of the month",
      "Time",
      "AM/PM",
      "Your Metabase timezone",
    ];

    it.each([
      ["hourly", "0 0 * * * ? *", ["Frequency"]],
      [
        "daily",
        "0 0 8 * * ? *",
        ["Frequency", "Time", "AM/PM", "Your Metabase timezone"],
      ],
      [
        "weekly",
        "0 0 8 ? * 2 *",
        [
          "Frequency",
          "Day of the week",
          "Time",
          "AM/PM",
          "Your Metabase timezone",
        ],
      ],
      [
        "monthly first weekday",
        "0 0 8 ? * 2#1 *",
        [
          "Frequency",
          "First, 15th, or last of the month",
          "Day of the month",
          "Time",
          "AM/PM",
          "Your Metabase timezone",
        ],
      ],
      [
        "monthly last weekday",
        "0 0 8 ? * 2L *",
        [
          "Frequency",
          "First, 15th, or last of the month",
          "Day of the month",
          "Time",
          "AM/PM",
          "Your Metabase timezone",
        ],
      ],
      [
        "monthly mid (15th)",
        "0 0 8 15 * ? *",
        [
          "Frequency",
          "First, 15th, or last of the month",
          "Time",
          "AM/PM",
          "Your Metabase timezone",
        ],
      ],
    ])("renders the right fields for %s", (_label, cronString, expected) => {
      setup({ value: scheduleFromCron(cronString) });
      expected.forEach((label) => {
        expect(screen.getByLabelText(label)).toBeInTheDocument();
      });
      ALL_SCHEDULE_FIELD_LABELS.filter(
        (label) => !expected.includes(label),
      ).forEach((label) => {
        expect(screen.queryByLabelText(label)).not.toBeInTheDocument();
      });
    });
  });

  describe("write path", () => {
    const pickField = async (
      componentType: ScheduleComponentType,
      optionToClick: string,
    ) => {
      if (componentType === "amPm") {
        await userEvent.click(
          screen.getByRole("radio", { name: optionToClick }),
        );
        return;
      }
      const testIdMap: Record<
        Exclude<ScheduleComponentType, "amPm">,
        string
      > = {
        frequency: "select-frequency",
        frame: "select-frame",
        weekdayOfMonth: "select-weekday-of-month",
        weekday: "select-weekday",
        time: "select-time",
        minute: "select-minute",
      };
      const testId = testIdMap[componentType];
      await userEvent.click(screen.getByTestId(testId));
      const listbox = await screen.findByRole("listbox");
      await userEvent.click(
        within(listbox).getByRole("option", { name: optionToClick }),
      );
    };

    type WriteCase = [
      label: string,
      initialCronString: string,
      clicks: Partial<Record<ScheduleComponentType, string>>,
      expectedCron: string,
    ];

    const cases: WriteCase[] = [
      // Switching back to hourly from daily
      [
        "switch to hourly",
        "0 0 8 * * ? *",
        { frequency: "hourly" },
        "0 0 * * * ? *",
      ],
      // Daily defaults
      [
        "daily default time",
        "0 0 * * * ? *",
        { frequency: "daily" },
        "0 0 8 * * ? *",
      ],
      // Daily with explicit time/AM-PM, including 12-hour boundary
      [
        "daily 9 AM (default)",
        "0 0 * * * ? *",
        { frequency: "daily", time: "9:00" },
        "0 0 9 * * ? *",
      ],
      [
        "daily 9 PM",
        "0 0 * * * ? *",
        { frequency: "daily", time: "9:00", amPm: "PM" },
        "0 0 21 * * ? *",
      ],
      [
        "daily 12 AM",
        "0 0 * * * ? *",
        { frequency: "daily", time: "12:00", amPm: "AM" },
        "0 0 0 * * ? *",
      ],
      // Weekly across all weekdays + AM/PM boundary cases
      [
        "weekly Monday 12 AM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Monday", time: "12:00", amPm: "AM" },
        "0 0 0 ? * 2 *",
      ],
      [
        "weekly Tuesday 2 AM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Tuesday", time: "2:00", amPm: "AM" },
        "0 0 2 ? * 3 *",
      ],
      [
        "weekly Wednesday 4 AM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Wednesday", time: "4:00", amPm: "AM" },
        "0 0 4 ? * 4 *",
      ],
      [
        "weekly Thursday 6 AM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Thursday", time: "6:00", amPm: "AM" },
        "0 0 6 ? * 5 *",
      ],
      [
        "weekly Friday 8 AM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Friday", time: "8:00", amPm: "AM" },
        "0 0 8 ? * 6 *",
      ],
      [
        "weekly Saturday 10 AM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Saturday", time: "10:00", amPm: "AM" },
        "0 0 10 ? * 7 *",
      ],
      [
        "weekly Sunday 12 PM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Sunday", time: "12:00", amPm: "PM" },
        "0 0 12 ? * 1 *",
      ],
      [
        "weekly Sunday 1 PM",
        "0 0 * * * ? *",
        { frequency: "weekly", weekday: "Sunday", time: "1:00", amPm: "PM" },
        "0 0 13 ? * 1 *",
      ],
      // Monthly variants
      [
        "monthly first Sunday 12 AM",
        "0 0 * * * ? *",
        {
          frequency: "monthly",
          frame: "first",
          weekdayOfMonth: "Sunday",
          time: "12:00",
          amPm: "AM",
        },
        "0 0 0 ? * 1#1 *",
      ],
      [
        "monthly first Monday 2 AM",
        "0 0 * * * ? *",
        {
          frequency: "monthly",
          frame: "first",
          weekdayOfMonth: "Monday",
          time: "2:00",
          amPm: "AM",
        },
        "0 0 2 ? * 2#1 *",
      ],
      [
        "monthly last Tuesday 12 AM",
        "0 0 * * * ? *",
        {
          frequency: "monthly",
          frame: "last",
          weekdayOfMonth: "Tuesday",
          time: "12:00",
          amPm: "AM",
        },
        "0 0 0 ? * 3L *",
      ],
      [
        "monthly 15th 12 AM",
        "0 0 * * * ? *",
        { frequency: "monthly", frame: "15th", time: "12:00", amPm: "AM" },
        "0 0 0 15 * ? *",
      ],
      [
        "monthly 15th 11 PM",
        "0 0 * * * ? *",
        { frequency: "monthly", frame: "15th", time: "11:00", amPm: "PM" },
        "0 0 23 15 * ? *",
      ],
      [
        "monthly first calendar day 3 PM",
        "0 0 * * * ? *",
        {
          frequency: "monthly",
          frame: "first",
          weekdayOfMonth: "calendar day",
          time: "3:00",
          amPm: "PM",
        },
        "0 0 15 1 * ? *",
      ],
      // Default-filling when only the frequency changes
      [
        "switch daily to monthly defaults to first of month",
        "0 0 8 * * ? *",
        { frequency: "monthly" },
        "0 0 8 1 * ? *",
      ],
      [
        "switch weekly to monthly keeps the weekday",
        "0 0 8 ? * 6 *",
        { frequency: "monthly" },
        "0 0 8 ? * 6#1 *",
      ],
      [
        "switch weekly to daily keeps the time",
        "0 0 20 ? * 6 *",
        { frequency: "daily" },
        "0 0 20 * * ? *",
      ],
      [
        "switch daily loaded from a cron with a hidden minute to weekly defaults to Monday, keeps the hour and drops the minute",
        "0 30 15 * * ? *",
        { frequency: "weekly" },
        "0 0 15 ? * 2 *",
      ],
      [
        "changing the time on a daily loaded from a cron with a hidden minute drops the minute",
        "0 30 15 * * ? *",
        { time: "10:00" },
        "0 0 22 * * ? *",
      ],
      [
        "switch monthly to daily clears frame and weekday",
        "0 0 8 ? * 2#1 *",
        { frequency: "daily" },
        "0 0 8 * * ? *",
      ],
      // Default-filling when only the monthly frame changes
      [
        "switch 15th to first keeps calendar day",
        "0 0 8 15 * ? *",
        { frame: "first" },
        "0 0 8 1 * ? *",
      ],
      [
        "switch 15th to last keeps calendar day",
        "0 0 8 15 * ? *",
        { frame: "last" },
        "0 0 8 L * ? *",
      ],
      [
        "switch first to 15th clears the weekday",
        "0 0 8 ? * 2#1 *",
        { frame: "15th" },
        "0 0 8 15 * ? *",
      ],
      [
        "switch first to last keeps the weekday",
        "0 0 8 ? * 2#1 *",
        { frame: "last" },
        "0 0 8 ? * 2L *",
      ],
    ];

    it.each(cases)(
      "%s",
      async (_label, initialCronString, clicks, expectedCron) => {
        const { onScheduleChange } = setup({
          value: scheduleFromCron(initialCronString),
        });
        // Unjustified type cast. FIXME
        for (const entry of Object.entries(clicks) as [
          ScheduleComponentType,
          string,
        ][]) {
          await pickField(entry[0], entry[1]);
        }
        expect(onScheduleChange).toHaveBeenCalled();
        const lastEvent = checkNotNull(onScheduleChange.mock.calls.at(-1))[0];
        expect(lastEvent.cronString).toBe(expectedCron);
      },
    );

    it("does not carry a minute past the hour into a type that hides it", async () => {
      const { onScheduleChange } = setup({
        value: scheduleFromCron("0 0 * * * ? *"),
        minutesOnHourPicker: true,
      });

      await pickField("minute", "15");
      await pickField("frequency", "daily");

      expect(screen.queryByTestId("select-minute")).not.toBeInTheDocument();
      const lastEvent = checkNotNull(onScheduleChange.mock.calls.at(-1))[0];
      expect(lastEvent.cronString).toBe("0 0 8 * * ? *");
    });

    it("does not carry a minute named by a custom cron expression into a type that hides it", async () => {
      const { onScheduleChange } = setup({
        value: { schedule_type: "cron", cron: "0 15 8 * * ? *" },
      });

      await pickField("frequency", "daily");

      expect(screen.getByTestId("select-time")).toHaveValue("8:00");
      expectAmPmToBe("AM");
      const lastEvent = checkNotNull(onScheduleChange.mock.calls.at(-1))[0];
      expect(lastEvent.cronString).toBe("0 0 8 * * ? *");
    });

    it("keeps the day of the month a custom cron expression names", async () => {
      setup({ value: { schedule_type: "cron", cron: "0 0 8 15 * ? *" } });

      await pickField("frequency", "monthly");

      expect(getInputValues()).toEqual(["monthly", "15th", "8:00"]);
    });

    describe("with defaults that supply no hour", () => {
      it("leaves the time unpicked when the previous type had no time", async () => {
        const { onScheduleChange } = setup({
          value: { schedule_type: "cron", cron: "0 0 * * * ? *" },
          getDefaults: getDefaultsWithoutHour,
        });

        await pickField("frequency", "daily");

        expect(screen.getByTestId("select-time")).toHaveValue("");
        expectAmPmToBe("AM");
        const lastEvent = checkNotNull(onScheduleChange.mock.calls.at(-1))[0];
        expect(lastEvent.cronString).toBeNull();
      });

      it("keeps the time a custom cron expression named", async () => {
        const { onScheduleChange } = setup({
          value: { schedule_type: "cron", cron: "0 0 15 1 * ? *" },
          getDefaults: getDefaultsWithoutHour,
        });

        await pickField("frequency", "daily");

        expect(screen.getByTestId("select-time")).toHaveValue("3:00");
        expectAmPmToBe("PM");
        const lastEvent = checkNotNull(onScheduleChange.mock.calls.at(-1))[0];
        expect(lastEvent.cronString).toBe("0 0 15 * * ? *");
      });

      it("lets the user pick AM/PM before the time, without picking a time for them", async () => {
        const { onScheduleChange } = setup({
          value: { schedule_type: "daily", schedule_hour: null },
          getDefaults: getDefaultsWithoutHour,
        });

        await pickField("amPm", "PM");

        expectAmPmToBe("PM");
        expect(screen.getByTestId("select-time")).toHaveValue("");
        expect(onScheduleChange).not.toHaveBeenCalled();

        await pickField("time", "8:00");

        const lastEvent = checkNotNull(onScheduleChange.mock.calls.at(-1))[0];
        expect(lastEvent.cronString).toBe("0 0 20 * * ? *");
      });
    });
  });
});

describe("Schedule i18n (metabase#77265)", () => {
  // Mirrors the real hu.po: "Minute" is only a {0}-carrying plural entry, plus a
  // clean standalone "Minutes". A bare ngettext plural here would render "{0} perc".
  const HU_LOCALE = {
    headers: {
      language: "hu",
      "plural-forms": "nplurals=2; plural=(n != 1);",
    },
    translations: {
      "": {
        Minute: {
          msgid_plural: "{0} Minutes",
          msgstr: ["Perc", "{0} perc"],
        },
        Minutes: {
          msgstr: ["Percek"],
        },
      },
    },
  };

  afterEach(() => {
    setLocalization({
      headers: {
        language: "en",
        "plural-forms": "nplurals=2; plural=(n != 1);",
      },
      translations: { "": {} },
    });
  });

  it("renders the plural unit without leaking a {0} placeholder", () => {
    setLocalization(HU_LOCALE);
    const { container } = setup({ value: scheduleFromCron("0 0/5 * * * ? *") });
    expect(container).not.toHaveTextContent(/\{\s*0\s*\}/);
    expect(screen.getByText("percek")).toBeInTheDocument();
  });

  it("renders the singular unit without leaking a {0} placeholder", () => {
    setLocalization(HU_LOCALE);
    const { container } = setup({ value: scheduleFromCron("0 0/1 * * * ? *") });
    expect(container).not.toHaveTextContent(/\{\s*0\s*\}/);
    expect(screen.getByText("perc")).toBeInTheDocument();
  });
});
