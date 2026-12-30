const { recordRun } = require("./record-run");

recordRun(__filename);

throw new Error("This file does not load");
