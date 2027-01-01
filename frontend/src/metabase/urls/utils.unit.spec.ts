import { setupBasename } from "__support__/basename";
import { setBasename } from "metabase/utils/basename";

import {
  appendNameSlug,
  getSubpathSafeUrl,
  getUrlUnderBasename,
  openInNewTab,
  parseBooleanParam,
  parseEnumParam,
  parseListParam,
  parseNumberParam,
  parseStringParam,
  stripSlugs,
} from "./utils";

const fakeBasename = "foobar";

const mockWindowOpen = jest.spyOn(window, "open").mockImplementation();

describe("utils", () => {
  setupBasename(fakeBasename);

  afterEach(() => {
    mockWindowOpen.mockClear();
  });

  describe("getSubpathSafeUrl", () => {
    it("should return basename if url is an empty string", () => {
      expect(getSubpathSafeUrl("")).toBe(fakeBasename);
    });

    it("should return subpath-safe url", () => {
      expect(getSubpathSafeUrl("/baz")).toBe(`${fakeBasename}/baz`);
    });

    it("should return subpath-safe url if url does not have leading `/` character", () => {
      expect(getSubpathSafeUrl("baz")).toBe(`${fakeBasename}/baz`);
    });

    it("should return original url if the basename is empty", () => {
      setBasename("");

      expect(getSubpathSafeUrl("baz")).toBe("baz");
    });
  });

  describe("openInNewTab", () => {
    it.each(["", "/", "/baz"])(
      "should open the provided link in a new tab",
      (url) => {
        openInNewTab(url);

        expect(mockWindowOpen).toHaveBeenCalledTimes(1);
        expect(mockWindowOpen).toHaveBeenCalledWith(url, "_blank");
      },
    );
  });
});

describe("getUrlUnderBasename", () => {
  const ABSOLUTE = "https://mb.example.com";

  describe.each([
    { basename: "", origin: "", prefix: "" },
    { basename: "/metabase", origin: "", prefix: "/metabase" },
    {
      basename: `${ABSOLUTE}/metabase`,
      origin: ABSOLUTE,
      prefix: `${ABSOLUTE}/metabase`,
    },
  ])("with basename '$basename'", ({ basename, origin, prefix }) => {
    setupBasename(basename);

    it.each(["/dashboard/1", "/metabasefoo/x", "/Metabase/x", "/"])(
      "should put the basename in front of %s",
      (url) => {
        expect(getUrlUnderBasename(url)).toBe(`${prefix}${url}`);
      },
    );

    it.each([
      "/metabase/dashboard/1",
      "/metabase",
      "/metabase?x=1",
      "/metabase#a",
    ])("should add only the basename's origin to %s", (url) => {
      expect(getUrlUnderBasename(url)).toBe(basename ? `${origin}${url}` : url);
    });

    it.each([
      "//evil.com/a",
      "dashboard/1",
      "https://other.com/a",
      "mailto:a@b.c",
      "#a",
    ])("should return %s unchanged", (url) => {
      expect(getUrlUnderBasename(url)).toBe(url);
    });
  });

  it.each([
    {
      basename: "/metabase",
      url: "/dashboard/1",
      expected: "/metabase/dashboard/1",
    },
    {
      basename: "/metabase",
      url: "/metabase/dashboard/1",
      expected: "/metabase/dashboard/1",
    },
    {
      basename: `${ABSOLUTE}/metabase`,
      url: "/dashboard/1",
      expected: "https://mb.example.com/metabase/dashboard/1",
    },
    {
      basename: `${ABSOLUTE}/metabase`,
      url: "/metabase/dashboard/1",
      expected: "https://mb.example.com/metabase/dashboard/1",
    },
    {
      basename: ABSOLUTE,
      url: "/dashboard/1",
      expected: "https://mb.example.com/dashboard/1",
    },
  ])(
    "should resolve $url to $expected under $basename",
    ({ basename, url, expected }) => {
      setBasename(basename);
      try {
        expect(getUrlUnderBasename(url)).toBe(expected);
      } finally {
        setBasename("");
      }
    },
  );
});

describe("parseStringParam", () => {
  it.each([
    { value: "hello", expected: "hello" },
    { value: "", expected: "" },
    { value: 123, expected: undefined },
    { value: null, expected: undefined },
    { value: undefined, expected: undefined },
  ])("should parse $value", ({ value, expected }) => {
    expect(parseStringParam(value)).toBe(expected);
  });
});

describe("parseNumberParam", () => {
  it.each<{ value: unknown; expected: number | undefined }>([
    { value: "123", expected: 123 },
    { value: "3.14", expected: 3.14 },
    { value: "abc", expected: undefined },
    { value: "", expected: undefined },
    { value: "   ", expected: undefined },
    { value: 123, expected: undefined },
  ])("should parse $value", ({ value, expected }) => {
    expect(parseNumberParam(value)).toBe(expected);
  });
});

describe("parseBooleanParam", () => {
  it.each([
    { value: "true", expected: true },
    { value: "false", expected: false },
    { value: "yes", expected: undefined },
    { value: true, expected: undefined },
    { value: null, expected: undefined },
  ])("should parse $value", ({ value, expected }) => {
    expect(parseBooleanParam(value)).toBe(expected);
  });
});

describe("parseEnumParam", () => {
  const items: readonly string[] = ["a", "b", "c"];

  it.each<{ value: unknown; expected: string | undefined }>([
    { value: "a", expected: "a" },
    { value: "b", expected: "b" },
    { value: "d", expected: undefined },
    { value: 123, expected: undefined },
  ])("should parse $value", ({ value, expected }) => {
    expect(parseEnumParam(value, items)).toBe(expected);
  });
});

describe("parseListParam", () => {
  it("should parse array of strings", () => {
    const result = parseListParam(["a", "b"], parseStringParam);
    expect(result).toEqual(["a", "b"]);
  });

  it("should wrap single value in array", () => {
    const result = parseListParam("single", parseStringParam);
    expect(result).toEqual(["single"]);
  });

  it("should filter out invalid items", () => {
    const result = parseListParam(["a", 123, "b"], parseStringParam);
    expect(result).toEqual(["a", "b"]);
  });

  it("should return undefined for null/undefined", () => {
    expect(parseListParam(null, parseStringParam)).toBeUndefined();
    expect(parseListParam(undefined, parseStringParam)).toBeUndefined();
  });

  it("should return undefined for an absent search param", () => {
    const params = new URLSearchParams("?other=a");
    expect(
      parseListParam(params.getAll("missing"), parseStringParam),
    ).toBeUndefined();
  });
});

describe("appendNameSlug", () => {
  it("should append a slug of the name to the id", () => {
    expect(appendNameSlug(12, "Orders by Month")).toBe("12-orders-by-month");
  });

  it("should return the bare id when there is no name", () => {
    expect(appendNameSlug(12)).toBe("12");
    expect(appendNameSlug(12, null)).toBe("12");
    expect(appendNameSlug(12, "")).toBe("12");
  });

  it("should return the bare id when the name has no sluggable characters", () => {
    expect(appendNameSlug(12, "🙂")).toBe("12");
  });
});

describe("stripSlugs", () => {
  it("should remove slugs after numeric path segments", () => {
    expect(stripSlugs("/data-studio/transforms/12-my-transform/run")).toBe(
      "/data-studio/transforms/12/run",
    );
    expect(stripSlugs("/collection/1-a/timelines/2-b/events/3-c/edit")).toBe(
      "/collection/1/timelines/2/events/3/edit",
    );
  });

  it("should keep paths without slugs unchanged", () => {
    expect(stripSlugs("/data-studio/transforms/12/run")).toBe(
      "/data-studio/transforms/12/run",
    );
  });

  it("should keep the query string and hash", () => {
    expect(stripSlugs("/metric/5-revenue?tab=1#x")).toBe("/metric/5?tab=1#x");
  });
});
