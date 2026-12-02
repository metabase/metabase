const { recordRun } = require("./record-run");

recordRun(__filename);

test("keeps a canvas context on an object that the runner shares", () => {
  process.keptCanvasContext = document.createElement("canvas").getContext("2d");
});
