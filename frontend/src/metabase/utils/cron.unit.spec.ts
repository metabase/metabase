import { validateCronExpression } from "./cron";

const FIELD_CASES = [
  {
    field: "number of fields",
    valid: ["0 0 9 * * ?", "0 0 9 * * ? 2030", "0 0 9 * * ? "],
    invalid: ["", "0", "0 9 * * ?", "0 0 9 * * ? 2030 *", "0  0 9 * * ?"],
  },
  {
    field: "seconds",
    valid: ["* 0 9 * * ?", "59 0 9 * * ?", "*/15 0 9 * * ?", "0-30 0 9 * * ?"],
    invalid: ["60 0 9 * * ?", "*/60 0 9 * * ?", "? 0 9 * * ?"],
  },
  {
    field: "minutes",
    valid: [
      "0 * 9 * * ?",
      "0 59 9 * * ?",
      "0 05 9 * * ?",
      "0 0,15,30,45 9 * * ?",
      "0 0-30 9 * * ?",
      "0 0-10,30,45-50 9 * * ?",
      "0 */15 9 * * ?",
      "0 5/15 9 * * ?",
      "0 /15 9 * * ?",
    ],
    invalid: [
      "0 60 9 * * ?",
      "0 0-60 9 * * ?",
      "0 0,60 9 * * ?",
      "0 */60 9 * * ?",
      "0 abc 9 * * ?",
      "0 JAN 9 * * ?",
      "0 ? 9 * * ?",
      "0 L 9 * * ?",
    ],
  },
  {
    field: "hours",
    valid: [
      "0 0 0 * * ?",
      "0 0 23 * * ?",
      "0 0 9-17 * * ?",
      "0 0 9,12,18 * * ?",
      "0 0 */2 * * ?",
    ],
    invalid: [
      "0 0 24 * * ?",
      "0 0 0-24 * * ?",
      "0 0 */24 * * ?",
      "0 0 L * * ?",
    ],
  },
  {
    field: "day of month",
    valid: [
      "0 0 9 1 * ?",
      "0 0 9 31 * ?",
      "0 0 9 1-15 * ?",
      "0 0 9 1,15 * ?",
      "0 0 9 */5 * ?",
      "0 0 9 1/5 * ?",
      "0 0 9 L * ?",
      "0 0 9 l * ?",
      "0 0 9 LW * ?",
      "0 0 9 L-3 * ?",
      "0 0 9 L-30 * ?",
      "0 0 9 15W * ?",
      "0 0 9 ? * MON",
    ],
    invalid: [
      "0 0 9 0 * ?",
      "0 0 9 32 * ?",
      "0 0 9 1-32 * ?",
      "0 0 9 1,32 * ?",
      "0 0 9 1/32 * ?",
      "0 0 9 L-0 * ?",
      "0 0 9 L-31 * ?",
      "0 0 9 5L * ?",
      "0 0 9 W * ?",
      "0 0 9 15 * *",
      "0 0 9 15 * MON",
    ],
  },
  {
    field: "month",
    valid: [
      "0 0 9 * 1 ?",
      "0 0 9 * 12 ?",
      "0 0 9 * JAN ?",
      "0 0 9 * dec ?",
      "0 0 9 * 1-6 ?",
      "0 0 9 * JAN-JUN ?",
      "0 0 9 * 1,6,12 ?",
      "0 0 9 * JAN,JUL ?",
      "0 0 9 * 1/3 ?",
    ],
    invalid: [
      "0 0 9 * 0 ?",
      "0 0 9 * 13 ?",
      "0 0 9 * 1-13 ?",
      "0 0 9 * JAN-13 ?",
      "0 0 9 * FOO ?",
      "0 0 9 * 1/13 ?",
    ],
  },
  {
    field: "day of week",
    valid: [
      "0 0 9 ? * *",
      "0 0 9 ? * 1",
      "0 0 9 ? * 7",
      "0 0 9 ? * MON",
      "0 0 9 ? * mon",
      "0 0 9 ? * 1-5",
      "0 0 9 ? * MON-FRI",
      "0 0 9 ? * MON,WED,FRI",
      "0 0 9 ? * 1/2",
      "0 0 9 ? * 6#3",
      "0 0 9 ? * L",
      "0 0 9 ? * 6L",
    ],
    invalid: [
      "0 0 9 ? * 0",
      "0 0 9 ? * 8",
      "0 0 9 ? * 1-8",
      "0 0 9 ? * FOO",
      "0 0 9 ? * 6#6",
      "0 0 9 ? * 8#3",
      "0 0 9 ? * 1/8",
      "0 0 9 ? * ?",
      "0 0 9 * * *",
    ],
  },
  {
    field: "year",
    valid: [
      "0 0 9 * * ? *",
      "0 0 9 * * ? 1970",
      "0 0 9 * * ? 2099",
      "0 0 9 * * ? 2030-2035",
      "0 0 9 * * ? 2030,2031",
      "0 0 9 * * ? 2030/5",
    ],
    invalid: [
      "0 0 9 * * ? 1969",
      "0 0 9 * * ? 2100",
      "0 0 9 * * ? 2031-2030",
      "0 0 9 * * ? 2030-2100",
      "0 0 9 * * ? 2030,2100",
      "0 0 9 * * ? 1960/5",
      "0 0 9 * * ? 2030/130",
    ],
  },
];

const QUARTZ_ACCEPTED = [
  "0 0-30/5 9 * * ?",
  "0 0 9 l-5 * ?",
  "0 0 9 * */3 ?",
  "0 0 9 * JAN,MAR-MAY ?",
  "0 0 9 ? * */2",
  "0 0 9 ? * MON,WED-FRI",
  "0 0 9 ? * MON-FRI,SUN",
  "0 0 9 ? * MON#2",
  "0 0 9 ? * FRIL",
];

const QUARTZ_REJECTED_OR_READ_DIFFERENTLY = [
  "0 15W 9 * * ?",
  "0 5- 9 * * ?",
  "0 5X 9 * * ?",
  "0 */0 9 * * ?",
  "0 0 9 * * L",
  "0 0 9 1,15W * ?",
  "0 0 9 1-15W * ?",
  "0 0 9 ? * 6#3,2",
];

const ERROR_MESSAGES = [
  ["", "Invalid cron expression"],
  ["0 9 * * ?", "Invalid cron expression"],
  [
    "0 60 9 * * ?",
    "Minute and second values must be between 0 and 59 and hour values must be between 0 and 23",
  ],
  ["0 */60 9 * * ?", "Invalid cron expression"],
  ["0 0 9 1,32 * ?", "Day of month values must be between 1 and 31"],
  ["0 0 9 32 * ?", "Invalid cron expression"],
  [
    "0 0 9 1/32 * ?",
    "(Day of month) - Expression 32 is not a valid increment value. Accepted values are 0-31",
  ],
  ["0 0 9 L-31 * ?", "Offset from last day must be less or equal 30"],
  ["0 60 9 1/2 * ?", "Day of month values must be between 1 and 31"],
  ["0 60 9 1-15 * ?", "Offset from last day must be less or equal 30"],
  ["0 0 9 * 13 ?", "Month values must be between 1 and 12"],
  [
    "0 0 9 * FOO ?",
    "Month values must be JAN, FEB, MAR, APR, MAY, JUN, JUL, AUG, SEP, OCT, NOV, DEC or between 1 and 12",
  ],
  [
    "0 0 9 * 1/13 ?",
    "(Month) - Expression 13 is not a valid increment value. Accepted values are 0-12",
  ],
  ["0 0 9 ? * 8", "Day-of-week values must be between 1 and 7"],
  [
    "0 0 9 ? * FOO",
    "Day-of-week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L #",
  ],
  [
    "0 0 9 ? * 1/8",
    "Expression 8 is not a valid increment value. Accepted values are 0-7",
  ],
  [
    "0 0 9 ? * 8#3",
    "Unsupported day of week value. Possible values are 1-7 or SUN-SAT , - * ? / L #",
  ],
  ["0 0 9 ? * 6#6", "A numeric value between 1 and 5 must follow the # option"],
  ["0 0 9 * * *", "You must use ? in the day-of-week or day-of-month field"],
  [
    "0 0 9 ? * ?",
    "Day-of-week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L #",
  ],
  [
    "0 0 9 15 * MON",
    "Day-of-Week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L # or * or /",
  ],
  ["0 0 9 * * ? 2031-2030", "Start year must be less than stop year"],
  [
    "0 0 9 * * ? 2100",
    "Unsupported year value. Possible values are 1970-2099 , - * /",
  ],
  [
    "0 0 9 * * ? 1960/5",
    "(Year) - Unsupported value 1960 for field. Possible values are 1970-2099 , - * /",
  ],
  [
    "0 0 9 * * ? 2030/130",
    "(Year) - Expression 130 is not a valid increment value. Accepted values are 0-129",
  ],
  ["0 0 9 * * ? 2030-2100", "Invalid cron expression"],
  ["0 0 9 * * ? -2030", "Start year must be less than stop year"],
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

  describe("expressions that Quartz accepts", () => {
    it.each(QUARTZ_ACCEPTED)("should reject %p", (expression) => {
      expect(validateCronExpression(expression)).toEqual(expect.any(String));
    });
  });

  describe("expressions that Quartz rejects or reads differently", () => {
    it.each(QUARTZ_REJECTED_OR_READ_DIFFERENTLY)(
      "should accept %p",
      (expression) => {
        expect(validateCronExpression(expression)).toBeUndefined();
      },
    );
  });

  it.each(ERROR_MESSAGES)(
    "should return the matching message for %p",
    (expression, message) => {
      expect(validateCronExpression(expression)).toBe(message);
    },
  );
});
