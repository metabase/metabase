import { encodeValue, hasOpenQuote, parseValues } from "./parse-values";

describe("parseValues", () => {
  it.each([
    ["Bob, Hope", ["Bob", "Hope"]],
    ['"Bob, Hope"', ["Bob, Hope"]],
    ['"Bob, Hope", Ann', ["Bob, Hope", "Ann"]],
    ['"Bob, Hope', ["Bob, Hope"]],
    ['5" pipe', ['5" pipe']],
    ['"Bob" Hope, Ann', ['"Bob" Hope', "Ann"]],
    [" , a,, ", ["a"]],
    ["", []],
  ])("parses %j", (text, values) => {
    expect(parseValues(text)).toEqual(values);
  });
});

describe("hasOpenQuote", () => {
  it.each([
    ['"Bob', true],
    ['"Bob, Hope"', false],
    ['5" pipe', false],
    ["Bob", false],
    ["", false],
  ])("reads %j as %s", (text, expected) => {
    expect(hasOpenQuote(text)).toBe(expected);
  });
});

describe("formatValue", () => {
  it.each([
    ["Bob", "Bob"],
    ["Hope, Bob", '"Hope, Bob"'],
    ['5" pipe', '5" pipe'],
    ['"Bob" Hope, Ann', '"\\"Bob\\" Hope, Ann"'],
    ['"Bob', '"\\"Bob"'],
    ["a\\b, c", '"a\\\\b, c"'],
  ])("formats %j", (value, text) => {
    expect(encodeValue(value)).toBe(text);
  });

  it.each([
    "Bob",
    "Hope, Bob",
    '5" pipe',
    '"Bob" Hope, Ann',
    '"Bob',
    "a\\b, c",
  ])("is read back by parseValues: %j", (value) => {
    expect(parseValues(encodeValue(value))).toEqual([value]);
  });
});
