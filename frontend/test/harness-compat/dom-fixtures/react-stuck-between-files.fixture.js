const { leaveReactStuckQuietly } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

// In a given order, React gets stuck when the pool sends the next file, after
// the last check of this file. In other runs this would break later files.
if (process.env.NT_FILE_ORDER !== undefined) {
  process.once("message", leaveReactStuckQuietly);
}

test("passes, and React gets stuck after the file ends", () => {});
