import { validateCronExpression } from "./cron";

const FIELD_CASES = [
  {
    field: "minutes",
    valid: [
      "* 9 * * ?",
      "0 9 * * ?",
      "59 9 * * ?",
      "05 9 * * ?",
      "0,15,30,45 9 * * ?",
      "0-30 9 * * ?",
      "50-10 9 * * ?",
      "0-10,30,45-50 9 * * ?",
      "*/15 9 * * ?",
      "/15 9 * * ?",
      "5/15 9 * * ?",
      "0-30/5 9 * * ?",
      "*/59 9 * * ?",
      "0, 9 * * ?",
    ],
    invalid: [
      "60 9 * * ?",
      "0-60 9 * * ?",
      "*/60 9 * * ?",
      "5/60 9 * * ?",
      "0- 9 * * ?",
      "0/ 9 * * ?",
      "abc 9 * * ?",
      "JAN 9 * * ?",
      "? 9 * * ?",
      "15W 9 * * ?",
      "6#3 9 * * ?",
    ],
  },
  {
    field: "hours",
    valid: [
      "0 0 * * ?",
      "0 23 * * ?",
      "0 9,17 * * ?",
      "0 8-17 * * ?",
      "0 22-2 * * ?",
      "0 */2 * * ?",
      "0 8-17/2 * * ?",
      "0 */23 * * ?",
    ],
    invalid: [
      "0 24 * * ?",
      "0 9-24 * * ?",
      "0 */24 * * ?",
      "0 ? * * ?",
      "0 6L * * ?",
    ],
  },
  {
    field: "day of month",
    valid: [
      "0 9 1 * ?",
      "0 9 31 * ?",
      "0 9 1,15 * ?",
      "0 9 1-5 * ?",
      "0 9 1-5,15 * ?",
      "0 9 25-5 * ?",
      "0 9 */2 * ?",
      "0 9 */31 * ?",
      "0 9 10/5 * ?",
      "0 9 10-20/5 * ?",
      "0 9 L * ?",
      "0 9 LW * ?",
      "0 9 L-3 * ?",
      "0 9 L-30 * ?",
      "0 9 L-3W * ?",
      "0 9 15W * ?",
      "0 9 1W * ?",
      "0 9 31W * ?",
      "0 9 l * ?",
      "0 9 lw * ?",
    ],
    invalid: [
      "0 9 0 * ?",
      "0 9 32 * ?",
      "0 9 1-32 * ?",
      "0 9 */32 * ?",
      "0 9 32W * ?",
      "0 9 L-31 * ?",
      "0 9 L- * ?",
      "0 9 15L * ?",
      "0 9 L,15 * ?",
      "0 9 15,L * ?",
      "0 9 15,LW * ?",
      "0 9 MON * ?",
      "0 9 6#3 * ?",
    ],
  },
  {
    field: "month",
    valid: [
      "0 9 ? 1 *",
      "0 9 ? 12 *",
      "0 9 ? JAN *",
      "0 9 ? DEC *",
      "0 9 ? jan *",
      "0 9 ? 1-3,6 *",
      "0 9 ? JAN-MAR *",
      "0 9 ? JAN,MAR-MAY *",
      "0 9 ? NOV-FEB *",
      "0 9 ? JAN,6 *",
      "0 9 ? */3 *",
      "0 9 ? */12 *",
      "0 9 ? 2/3 *",
      "0 9 ? 1-6/2 *",
    ],
    invalid: [
      "0 9 ? 0 *",
      "0 9 ? 13 *",
      "0 9 ? 1-13 *",
      "0 9 ? */13 *",
      "0 9 ? FOO *",
      "0 9 ? JAN-5 *",
      "0 9 ? 1-JAN *",
      "0 9 ? ? *",
      "0 9 ? 15W *",
      "0 9 ? 6L *",
    ],
  },
  {
    field: "day of week",
    valid: [
      "0 9 ? * 1",
      "0 9 ? * 7",
      "0 9 ? * SUN",
      "0 9 ? * SAT",
      "0 9 ? * mon",
      "0 9 ? * 2-6",
      "0 9 ? * 7-1",
      "0 9 ? * MON-FRI",
      "0 9 ? * FRI-MON",
      "0 9 ? * MON,WED,FRI",
      "0 9 ? * MON,WED-FRI",
      "0 9 ? * MON-FRI,SUN",
      "0 9 ? * MON,3",
      "0 9 ? * */2",
      "0 9 ? * */7",
      "0 9 ? * 2/2",
      "0 9 ? * 1-5/2",
      "0 9 ? * L",
      "0 9 ? * 6L",
      "0 9 ? * FRIL",
      "0 9 ? * fril",
      "0 9 ? * 6#3",
      "0 9 ? * FRI#3",
    ],
    invalid: [
      "0 9 ? * 0",
      "0 9 ? * 8",
      "0 9 ? * 1-8",
      "0 9 ? * */8",
      "0 9 ? * FOO",
      "0 9 ? * MON-5",
      "0 9 ? * 1-FRI",
      "0 9 ? * 8L",
      "0 9 ? * 0L",
      "0 9 ? * 6#0",
      "0 9 ? * 6#6",
      "0 9 ? * FRI#6",
      "0 9 ? * FRI#",
      "0 9 ? * 6#3,2#1",
      "0 9 ? * MON,FRIL",
      "0 9 ? * 6L,2",
      "0 9 ? * 15W",
    ],
  },
  {
    field: "day of month and day of week",
    valid: ["0 9 ? * *", "0 9 * * ?", "0 9 L * ?", "0 9 ? * L"],
    invalid: [
      "0 9 * * *",
      "0 9 1 * MON",
      "0 9 ? * ?",
      "0 9 L * L",
      "0 9 * * L",
      "0 9 ? * 1,?",
    ],
  },
];

const QUARTZ_PARTIAL_READS = [
  "5X 9 * * ?",
  "*X 9 * * ?",
  "0 9 ?X * MON",
  "0 9 1-15W * ?",
  "0 9 L-W * ?",
  "0 9 ? * MONDAY",
  "0 9 ? * MON-FRI/2",
  "0 9 ? JAN/2 *",
  "L 9 * * ?",
  "0 9 ? * LW",
  ", 9 * * ?",
];

const EXTRA_WHITESPACE = [
  "0 9 * * ? ",
  " 0 9 * * ?",
  "0  9 * * ?",
  "0\t9 * * ?",
  "5   0   *   Aug   ?",
];

const QUARTZ_UNCHECKED_VALUES = [
  "99 9 * * ?",
  "1-5/60 9 * * ?",
  "0 9 0W * ?",
  "0 9 5-0 * ?",
  "0 9 ? * 8#3",
];

const QUARTZ_DIFFERENT_READINGS = [
  "0 9 ? * MON,FRI#3",
  "0 9 ? * 6#3,2",
  "0 9 1,15W * ?",
  "0 9 1-5,15W * ?",
  "0 9 1,? * MON",
  "0 9 1 * MON,?",
  "*/0 9 * * ?",
  "5/0 9 * * ?",
  "0-5/0 9 * * ?",
  "0 9 ? * */0",
];

const ERROR_MESSAGES = [
  [
    "60 9 * * ?",
    "Minute and second values must be between 0 and 59 and hour values must be between 0 and 23",
  ],
  ["0 9 32 * ?", "Day of month values must be between 1 and 31"],
  ["0 9 L-31 * ?", "Offset from last day must be less or equal 30"],
  ["0 9 ? 13 *", "Month values must be between 1 and 12"],
  [
    "0 9 ? FOO *",
    "Month values must be JAN, FEB, MAR, APR, MAY, JUN, JUL, AUG, SEP, OCT, NOV, DEC or between 1 and 12",
  ],
  ["0 9 ? * 8", "Day-of-week values must be between 1 and 7"],
  [
    "0 9 ? * FOO",
    "Day-of-week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L #",
  ],
  ["0 9 ? * 6#6", "A numeric value between 1 and 5 must follow the # option"],
  ["0 9 * * *", "You must use ? in the day-of-week or day-of-month field"],
  ["0 9 ? * 6#3,2#1", "Invalid cron expression"],
  ["0 9 1,15W * ?", "Invalid cron expression"],
  ["0 9 1,? * MON", "Invalid cron expression"],
  ["*/0 9 * * ?", "Invalid cron expression"],
  ["0 9 * *", "Invalid cron expression"],
  ["", "Invalid cron expression"],
  ["   ", "Invalid cron expression"],
  ["0 9 * * ", "Invalid cron expression"],
  ["0 0 9 * * ?", "Seconds and year properties are not allowed"],
  ["0 0 9 * * ? 2030", "Seconds and year properties are not allowed"],
  ["0 0 9 * * ? 2030 ", "Seconds and year properties are not allowed"],
  ["0 0 9 * * ? 2030 1", "Invalid cron expression"],
];

describe("validateCronExpression", () => {
  describe.each(FIELD_CASES)("$field", ({ valid, invalid }) => {
    it.each(valid)("should accept %p", (expression) => {
      expect(validateCronExpression(expression)).toBeUndefined();
    });

    it.each(invalid)("should reject %p", (expression) => {
      expect(validateCronExpression(expression)).toEqual(expect.any(String));
    });
  });

  describe("expressions with extra whitespace around or between fields", () => {
    it.each(EXTRA_WHITESPACE)("should accept %p", (expression) => {
      expect(validateCronExpression(expression)).toBeUndefined();
    });
  });

  describe("expressions that Quartz reads only in part", () => {
    it.each(QUARTZ_PARTIAL_READS)("should reject %p", (expression) => {
      expect(validateCronExpression(expression)).toEqual(expect.any(String));
    });
  });

  describe("values that Quartz does not range-check", () => {
    it.each(QUARTZ_UNCHECKED_VALUES)("should reject %p", (expression) => {
      expect(validateCronExpression(expression)).toEqual(expect.any(String));
    });
  });

  describe("expressions that Quartz reads differently from how they are written", () => {
    it.each(QUARTZ_DIFFERENT_READINGS)("should reject %p", (expression) => {
      expect(validateCronExpression(expression)).toEqual(expect.any(String));
    });
  });

  it.each(ERROR_MESSAGES)(
    "should return the matching message for %p",
    (expression, message) => {
      expect(validateCronExpression(expression)).toBe(message);
    },
  );
});
