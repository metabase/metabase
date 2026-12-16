import {
  formatNumber,
  formatPercent,
  numberFormatterForOptions,
} from "./numbers";

describe("formatNumber", () => {
  describe("lakh-crore number format", () => {
    it.each([
      [125000, "1,25,000"],
      [12345678.5, "1,23,45,678.5"],
      [-125000, "-1,25,000"],
      [12345678901234567890n, "1,23,45,67,89,01,23,45,67,890"],
    ])(
      "groups %s with primary size 3 and secondary size 2",
      (value, expected) => {
        expect(formatNumber(value, { number_format: "lakh-crore" })).toBe(
          expected,
        );
      },
    );

    it.each([
      [100000, "1.00L"],
      [125000, "1.25L"],
      [10000000, "1.00Cr"],
      [123456789.12, "12.35Cr"],
      [-125000, "-1.25L"],
      [10000000n, "1.00Cr"],
      [99999, "1.00L"],
      [9999999, "1.00Cr"],
    ])("formats compact %s in lakhs or crores", (value, expected) => {
      expect(
        formatNumber(value, {
          number_format: "lakh-crore",
          compact: true,
          decimals: 2,
        }),
      ).toBe(expected);
    });

    it("preserves separator, decimal, currency, and negative-format options", () => {
      expect(
        formatNumber(125000.5, {
          number_format: "lakh-crore",
          number_separators: ",.",
          decimals: 2,
        }),
      ).toBe("1.25.000,50");
      expect(
        formatNumber(-125000, {
          number_format: "lakh-crore",
          negativeInParentheses: true,
        }),
      ).toBe("(1,25,000)");
      expect(
        formatNumber(125000, {
          number_format: "lakh-crore",
          number_style: "currency",
          currency: "INR",
          decimals: 2,
        }),
      ).toBe("₹1,25,000.00");
      expect(
        formatNumber(-123456789.12, {
          number_format: "lakh-crore",
          number_style: "currency",
          currency: "INR",
          compact: true,
          decimals: 2,
        }),
      ).toBe("-₹12.35Cr");
    });

    it("keeps thousands / millions as the default", () => {
      expect(formatNumber(125000)).toBe("125,000");
      expect(formatNumber(125000, { compact: true, decimals: 2 })).toBe(
        "125.00k",
      );
    });

    it("preserves currency label placement with the preset", () => {
      expect(
        formatNumber(125000, {
          number_format: "lakh-crore",
          number_style: "currency",
          currency: "INR",
          currency_position: "after",
          decimals: 2,
        }),
      ).toBe("1,25,000.00\u00a0₹");
      expect(
        formatNumber(-125000, {
          number_format: "lakh-crore",
          number_style: "currency",
          currency: "INR",
          currency_position: "after",
          compact: true,
          decimals: 2,
        }),
      ).toBe("-1.25L\u00a0₹");
    });
  });

  it.each([
    ["thousands", "12,345,678", "12.35M"],
    ["lakh-crore", "1,23,45,678", "1.23Cr"],
  ] as const)(
    "uses %s consistently for numbers and bigints",
    (number_format, full, compact) => {
      for (const value of [12345678, 12345678n]) {
        expect(formatNumber(value, { number_format })).toBe(full);
        expect(
          formatNumber(value, { number_format, compact: true, decimals: 2 }),
        ).toBe(compact);
      }
    },
  );

  it.each([
    ["thousands", "125,000.00"],
    ["lakh-crore", "1,25,000.00"],
  ] as const)(
    "keeps the %s format independent of currency",
    (number_format, expected) => {
      for (const currency of ["USD", "INR"]) {
        expect(
          formatNumber(125000, {
            number_format,
            number_style: "currency",
            currency,
            currency_in_header: true,
            type: "cell",
            decimals: 2,
          }),
        ).toBe(expected);
      }
    },
  );

  it("should respect the decimals setting even when compact is true (metabase#54063)", () => {
    const result = formatNumber(4.271250189320243, {
      compact: true,
      decimals: 0,
    });

    expect(result).toEqual("4");
  });

  it("should show the correct currency format (metabase#34242)", () => {
    const numberFormatter = numberFormatterForOptions({
      number_style: "currency",
      currency: "USD",
      currency_style: "symbol",
      maximumFractionDigits: 2,
    });

    const compactResult = formatNumber(-500000, {
      currency: "USD",
      number_style: "currency",
      currency_style: "symbol",
      currency_in_header: true,
      number_separators: ".,",
      _numberFormatter: numberFormatter,
      compact: true,
    });
    expect(compactResult).toEqual("-$500.0k");

    const fullResult = formatNumber(-500000, {
      compact: false,
      maximumFractionDigits: 2,
      currency: "USD",
      number_style: "currency",
      currency_style: "symbol",
      currency_in_header: true,
      number_separators: ".,",
      _numberFormatter: numberFormatter,
    });
    expect(fullResult).toEqual("-$500,000.00");
  });

  it("should work with scientific notation (metabase#25222)", () => {
    expect(
      formatNumber(0.000000000015, {
        number_style: "scientific",
      }),
    ).toEqual("1.5e-11");

    expect(
      formatNumber(1.000000015, {
        number_style: "scientific",
      }),
    ).toEqual("1.000000015e+0");

    expect(
      formatNumber(1.000015, {
        number_style: "scientific",
      }),
    ).toEqual("1.000015e+0");
  });

  describe("compact mode with decimals setting", () => {
    it("should respect various decimal settings in compact mode (metabase#63145)", () => {
      const value = 1234567;

      expect(
        formatNumber(value, {
          compact: true,
          decimals: 0,
        }),
      ).toBe("1M");

      expect(
        formatNumber(value, {
          compact: true,
          decimals: 1,
        }),
      ).toBe("1.2M");

      expect(
        formatNumber(value, {
          compact: true,
          decimals: 2,
        }),
      ).toBe("1.23M");

      expect(
        formatNumber(value, {
          compact: true,
          decimals: 3,
        }),
      ).toBe("1.235M");

      expect(
        formatNumber(value, {
          compact: true,
          decimals: 4,
        }),
      ).toBe("1.2346M");
    });
  });

  describe("formatNumber – compact rounding (metabase#59454)", () => {
    it("rounds billions with 0 decimals", () => {
      expect(
        formatNumber(1_499_999_999, {
          compact: true,
          maximumFractionDigits: 0,
        }),
      ).toBe("1B");
      expect(
        formatNumber(1_500_000_000, {
          compact: true,
          maximumFractionDigits: 0,
        }),
      ).toBe("2B");
      expect(
        formatNumber(1_949_999_999, {
          compact: true,
          maximumFractionDigits: 0,
        }),
      ).toBe("2B");
    });

    it("carries to the next unit at 999.5M (0 decimals)", () => {
      expect(
        formatNumber(999_499_999, { compact: true, maximumFractionDigits: 0 }),
      ).toBe("999M");
      expect(
        formatNumber(999_500_000, { compact: true, maximumFractionDigits: 0 }),
      ).toBe("1B");
    });

    it("keeps sign with rounding", () => {
      expect(
        formatNumber(-1_950_000_000, {
          compact: true,
          maximumFractionDigits: 0,
        }),
      ).toBe("-2B");
    });

    it("respects explicit decimals when provided", () => {
      expect(
        formatNumber(1_950_000_000, {
          compact: true,
          minimumFractionDigits: 1,
          maximumFractionDigits: 1,
        }),
      ).toBe("2.0B");
    });
  });

  it("should format 0 correctly", () => {
    expect(formatNumber(0)).toEqual("0");
  });

  it("should format 1 and -1 correctly", () => {
    expect(formatNumber(1)).toEqual("1");
    expect(formatNumber(-1)).toEqual("-1");
  });

  it("should format large positive and negative numbers correctly", () => {
    expect(formatNumber(10)).toEqual("10");
    expect(formatNumber(99999999)).toEqual("99,999,999");
    expect(formatNumber(-10)).toEqual("-10");
    expect(formatNumber(-99999999)).toEqual("-99,999,999");
  });

  it("should format large numbers correctly with non-default number separator", () => {
    const options = { number_separators: ",." };
    expect(formatNumber(10.1, options)).toEqual("10,1");
    expect(formatNumber(99999999.9, options)).toEqual("99.999.999,9");
    expect(formatNumber(-10.1, options)).toEqual("-10,1");
    expect(formatNumber(-99999999.9, options)).toEqual("-99.999.999,9");
  });

  it("should format to 2 significant digits", () => {
    expect(formatNumber(1 / 3)).toEqual("0.33");
    expect(formatNumber(-1 / 3)).toEqual("-0.33");
    expect(formatNumber(0.0001 / 3)).toEqual("0.000033");
  });

  describe("in enclosing negative mode", () => {
    it("should format -4 as (4)", () => {
      expect(formatNumber(-4, { negativeInParentheses: true })).toEqual("(4)");
    });

    it("should format 7 as 7", () => {
      expect(formatNumber(7, { negativeInParentheses: true })).toEqual("7");
    });

    it("should format 0 as 0", () => {
      expect(formatNumber(0, { negativeInParentheses: true })).toEqual("0");
    });
  });

  describe("in compact mode", () => {
    it("should format 0 as 0", () => {
      expect(formatNumber(0, { compact: true })).toEqual("0");
    });

    it("shouldn't display small numbers as 0", () => {
      expect(formatNumber(0.1, { compact: true })).toEqual("0.1");
      expect(formatNumber(-0.1, { compact: true })).toEqual("-0.1");
      expect(formatNumber(0.01, { compact: true })).toEqual("0.01");
      expect(formatNumber(-0.01, { compact: true })).toEqual("-0.01");
    });

    it("should round up and down", () => {
      expect(formatNumber(1.01, { compact: true })).toEqual("1.01");
      expect(formatNumber(-1.01, { compact: true })).toEqual("-1.01");
      expect(formatNumber(1.9, { compact: true })).toEqual("1.9");
      expect(formatNumber(-1.9, { compact: true })).toEqual("-1.9");
    });

    it("should format large numbers with metric units", () => {
      expect(formatNumber(1, { compact: true })).toEqual("1");
      expect(formatNumber(1000, { compact: true })).toEqual("1.0k");
      expect(formatNumber(1111, { compact: true })).toEqual("1.1k");
    });

    it("should format large numbers correctly with non-default number separator", () => {
      const options = { compact: true, number_separators: ",." };
      expect(formatNumber(10.1, options)).toEqual("10,1");
      expect(formatNumber(99999999.9, options)).toEqual("100,0M");
      expect(formatNumber(-10.1, options)).toEqual("-10,1");
      expect(formatNumber(-99999999.9, options)).toEqual("-100,0M");
    });

    it("should format big integers", () => {
      expect(formatNumber(9223372036854775807n, {})).toEqual(
        "9,223,372,036,854,775,807",
      );
    });

    it("should format big integers correctly with non-default number separators", () => {
      const options = { number_separators: ",." };
      expect(formatNumber(1000n, options)).toEqual("1.000");
    });

    it("should format big integers with scale options", () => {
      const options = { scale: 10 };
      expect(formatNumber(1000n, options)).toEqual("10,000");
    });

    it("should respect 'decimals' setting", () => {
      expect(formatNumber(500000, { compact: true, decimals: 0 })).toBe("500k");
      expect(formatNumber(500000, { compact: true })).toBe("500.0k");
      expect(formatNumber(10.1, { compact: true })).toBe("10.1");
      expect(formatNumber(10.1, { compact: true, decimals: 0 })).toBe("10");
      expect(formatNumber(99999999.9, { compact: true })).toBe("100.0M");
      expect(formatNumber(99999999.9, { compact: true, decimals: 0 })).toBe(
        "100M",
      );
    });

    it("should format percentages", () => {
      const options = { compact: true, number_style: "percent" };
      expect(formatNumber(0.867, { number_style: "percent" })).toEqual("86.7%");
      expect(formatNumber(1.2345, { number_style: "percent" })).toEqual(
        "123.45%",
      );
      expect(formatNumber(0, options)).toEqual("0%");
      expect(formatNumber(0.001, options)).toEqual("0.1%");
      expect(formatNumber(0.0001, options)).toEqual("0.01%");
      expect(formatNumber(0.001234, options)).toEqual("0.12%");
      expect(formatNumber(0.1, options)).toEqual("10%");
      expect(formatNumber(0.1234, options)).toEqual("12.34%");
      expect(formatNumber(0.019, options)).toEqual("1.9%");
      expect(formatNumber(0.021, options)).toEqual("2.1%");
      expect(formatNumber(11.11, options)).toEqual("1.1k%");
      expect(formatNumber(-0.22, options)).toEqual("-22%");
    });

    it("should format scientific notation", () => {
      const options = { compact: true, number_style: "scientific" };
      expect(formatNumber(0, options)).toEqual("0.0e+0");
      expect(formatNumber(0.0001, options)).toEqual("1.0e-4");
      expect(formatNumber(0.01, options)).toEqual("1.0e-2");
      expect(formatNumber(0.5, options)).toEqual("5.0e-1");
      expect(formatNumber(123456.78, options)).toEqual("1.2e+5");
      expect(formatNumber(-123456.78, options)).toEqual("-1.2e+5");
    });

    it("should obey custom separators in scientific notiation", () => {
      const options = {
        compact: true,
        number_style: "scientific",
        number_separators: ",.",
      };
      expect(formatNumber(0, options)).toEqual("0,0e+0");
      expect(formatNumber(0.0001, options)).toEqual("1,0e-4");
      expect(formatNumber(0.01, options)).toEqual("1,0e-2");
      expect(formatNumber(0.5, options)).toEqual("5,0e-1");
      expect(formatNumber(123456.78, options)).toEqual("1,2e+5");
      expect(formatNumber(-123456.78, options)).toEqual("-1,2e+5");
    });

    it("should format currency values", () => {
      const options = {
        compact: true,
        number_style: "currency",
        currency: "USD",
      };
      expect(formatNumber(0, options)).toEqual("$0.00");
      expect(formatNumber(0.001, options)).toEqual("$0.00");
      expect(formatNumber(7.24, options)).toEqual("$7.24");
      expect(formatNumber(7.249, options)).toEqual("$7.25");
      expect(formatNumber(724.9, options)).toEqual("$724.90");
      expect(formatNumber(1234.56, options)).toEqual("$1.2k");
      expect(formatNumber(1234567.89, options)).toEqual("$1.2M");
      expect(formatNumber(-1234567.89, options)).toEqual("-$1.2M");
      expect(formatNumber(1234567.89, { ...options, currency: "CNY" })).toEqual(
        "CN¥1.2M",
      );
      expect(
        formatNumber(1234567.89, { ...options, currency_style: "name" }),
      ).toEqual("$1.2M");
    });

    it.each([
      [2, "$2.00", "2.00\u00a0$"],
      [1200, "$1.2k", "1.2k\u00a0$"],
    ])(
      "preserves compact symbol placement for Name-style currency %s",
      (value, before, after) => {
        const options = {
          compact: true,
          number_style: "currency",
          currency: "USD",
          currency_style: "name",
        };
        expect(formatNumber(value, options)).toBe(before);
        expect(
          formatNumber(value, { ...options, currency_position: "after" }),
        ).toBe(after);
      },
    );
  });

  it("should format to correct number of decimal places", () => {
    expect(formatNumber(0.1)).toEqual("0.1");
    expect(formatNumber(0.11)).toEqual("0.11");
    expect(formatNumber(0.111)).toEqual("0.11");
    expect(formatNumber(0.01)).toEqual("0.01");
    expect(formatNumber(0.011)).toEqual("0.011");
    expect(formatNumber(0.0111)).toEqual("0.011");
    expect(formatNumber(1.1)).toEqual("1.1");
    expect(formatNumber(1.11)).toEqual("1.11");
    expect(formatNumber(1.111)).toEqual("1.11");
    expect(formatNumber(111.111)).toEqual("111.11");
  });

  describe("number_style = currency", () => {
    it("places the currency code before the amount with currency_style = code", () => {
      expect(
        formatNumber(39.72, {
          number_style: "currency",
          currency: "USD",
          currency_style: "code",
        }),
      ).toBe("USD\u00a039.72");
    });

    it.each([
      ["symbol", "EUR", "1,234.56\u00a0€"],
      ["code", "EUR", "1,234.56\u00a0EUR"],
      ["narrowSymbol", "USD", "1,234.56\u00a0$"],
      ["symbol", "BTC", "1,234.56\u00a0₿"],
    ])(
      "places the %s label for %s after the amount",
      (style, currency, expected) => {
        expect(
          formatNumber(1234.56, {
            number_style: "currency",
            currency,
            currency_style: style,
            currency_position: "after",
          }),
        ).toBe(expected);
      },
    );

    it("preserves signs, separators, scaling, and decimal places with a suffix", () => {
      expect(
        formatNumber(-1234.567, {
          number_style: "currency",
          currency: "EUR",
          currency_position: "after",
          number_separators: ",.",
          decimals: 2,
          scale: 10,
        }),
      ).toBe("-12.345,67\u00a0€");
      expect(
        formatNumber(-1234.56, {
          number_style: "currency",
          currency: "EUR",
          currency_position: "after",
          negativeInParentheses: true,
        }),
      ).toBe("(1,234.56\u00a0€)");
    });

    it.each(["before", "after"] as const)(
      "keeps currency names after the amount when position is %s",
      (position) => {
        expect(
          formatNumber(2, {
            number_style: "currency",
            currency: "EUR",
            currency_style: "name",
            currency_position: position,
            decimals: 0,
          }),
        ).toBe("2 euros");
      },
    );

    it.each([
      [0, "0.00\u00a0€"],
      [2, "2.00\u00a0€"],
      [-1200, "-1.2k\u00a0€"],
    ])("formats compact currency %s with a suffix", (value, expected) => {
      expect(
        formatNumber(value, {
          number_style: "currency",
          currency: "EUR",
          currency_position: "after",
          compact: true,
        }),
      ).toBe(expected);
    });

    it("omits the suffix when the currency is displayed in the header", () => {
      expect(
        formatNumber(-1234.56, {
          number_style: "currency",
          currency: "EUR",
          currency_position: "after",
          currency_in_header: true,
          type: "cell",
        }),
      ).toBe("-1,234.56");
    });

    it("should handle positive currency", () => {
      expect(
        formatNumber(1.23, { number_style: "currency", currency: "USD" }),
      ).toBe("$1.23");
    });

    it("should handle negative currency", () => {
      expect(
        formatNumber(-1.23, { number_style: "currency", currency: "USD" }),
      ).toBe("-$1.23");
    });

    describe("with currency_in_header = true and type = cell", () => {
      it("should handle positive currency", () => {
        expect(
          formatNumber(1.23, {
            number_style: "currency",
            currency: "USD",
            currency_in_header: true,
            type: "cell",
          }),
        ).toBe("1.23");
      });

      it("should handle negative currency", () => {
        expect(
          formatNumber(-1.23, {
            number_style: "currency",
            currency: "USD",
            currency_in_header: true,
            type: "cell",
          }),
        ).toBe("-1.23");
      });
    });
  });
});

describe("formatNumber with scale (multiply function)", () => {
  it("should multiply regular numbers with scale", () => {
    expect(formatNumber(5, { scale: 3 })).toBe("15");
    expect(formatNumber(2.5, { scale: 4 })).toBe("10");
  });

  it("should multiply bigint with integer scale", () => {
    expect(formatNumber(BigInt(5), { scale: 3 })).toBe("15");
    expect(formatNumber(BigInt(100), { scale: 7 })).toBe("700");
  });

  it("should convert bigint to number when scaling with float", () => {
    expect(formatNumber(BigInt(5), { scale: 2.5 })).toBe("12.5");
    expect(formatNumber(BigInt(10), { scale: 1.5 })).toBe("15");
  });

  it("should handle edge cases with scale", () => {
    expect(formatNumber(0, { scale: 5 })).toBe("0");
    expect(formatNumber(BigInt(0), { scale: 3 })).toBe("0");
    expect(formatNumber(BigInt(5), { scale: 0 })).toBe("0");
    expect(formatNumber(BigInt(5), { scale: 0.5 })).toBe("2.5");
  });

  it("should handle negative numbers with scale", () => {
    expect(formatNumber(-5, { scale: 3 })).toBe("-15");
    expect(formatNumber(BigInt(-5), { scale: 3 })).toBe("-15");
    expect(formatNumber(BigInt(-5), { scale: 2.5 })).toBe("-12.5");
  });
});

describe("formatNumber with duration style", () => {
  it("formats value as duration", () => {
    expect(formatNumber(72, { number_style: "duration" })).toBe("0:01:12");
    expect(
      formatNumber(BigInt(72_000), {
        number_style: "duration",
        duration_unit: "millisecond",
        duration_style: "narrow",
      }),
    ).toBe("1m 12s");
  });

  it("applies scale before reading value in duration unit", () => {
    expect(formatNumber(1.2, { number_style: "duration", scale: 60 })).toBe(
      "0:01:12",
    );
  });

  it("ignores decimals and compact", () => {
    expect(
      formatNumber(3723.25, {
        number_style: "duration",
        decimals: 3,
        compact: true,
      }),
    ).toBe("1:02:03");
  });

  it("wraps negative duration in parentheses when requested", () => {
    expect(
      formatNumber(-72, {
        number_style: "duration",
        negativeInParentheses: true,
      }),
    ).toBe("(0:01:12)");
  });
});

describe("formatPercent", () => {
  it("formats percent with two decimals", () => {
    expect(formatPercent(0.12245)).toBe("12.25 %");
    expect(formatPercent(0)).toBe("0.00 %");
  });
});

describe("numberFormatterForOptions caching", () => {
  it("keeps digit grouping correct when switching cached presets", () => {
    const thousands = numberFormatterForOptions({ number_format: "thousands" });
    const lakhCrore = numberFormatterForOptions({
      number_format: "lakh-crore",
    });

    expect(thousands.format(125000)).toBe("125,000");
    expect(lakhCrore.format(125000)).toBe("1,25,000");
    expect(
      numberFormatterForOptions({ number_format: "thousands" }).format(125000),
    ).toBe("125,000");
  });

  it("should reuse the formatter for equivalent options", () => {
    const options = { number_style: "currency" as const, currency: "EUR" };

    expect(numberFormatterForOptions(options)).toBe(
      numberFormatterForOptions({ ...options }),
    );
  });

  it("should build a separate formatter for different options", () => {
    const usd = numberFormatterForOptions({
      number_style: "currency",
      currency: "USD",
    });
    const eur = numberFormatterForOptions({
      number_style: "currency",
      currency: "EUR",
    });

    expect(eur).not.toBe(usd);
    expect(usd.format(1)).not.toBe(eur.format(1));
  });

  it("builds decimal formatter for styles Intl does not support", () => {
    expect(
      numberFormatterForOptions({ number_style: "duration" }).format(1234.5),
    ).toBe("1,234.5");
  });

  it("should evict the oldest formatter once the cache is full", async () => {
    jest.resetModules();
    const { numberFormatterForOptions: freshCache } = await import("./numbers");
    const oldest = freshCache({ minimumIntegerDigits: 7 });
    expect(freshCache({ minimumIntegerDigits: 7 })).toBe(oldest);

    // NUMBER_FORMATTER_CACHE_SIZE is 100, so this pushes the first entry out
    for (let digits = 0; digits <= 100; digits++) {
      freshCache({ maximumFractionDigits: digits });
    }

    expect(freshCache({ minimumIntegerDigits: 7 })).not.toBe(oldest);
  });
});
