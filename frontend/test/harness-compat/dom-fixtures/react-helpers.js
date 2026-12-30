// Shared by the fixtures that leave React stuck and the one that runs after
// them. Not a fixture itself.
const { Component, act, createElement, useEffect } = require("react");
const { createRoot } = require("react-dom/client");

globalThis.IS_REACT_ACT_ENVIRONMENT = true;

function ThrowingEffect() {
  useEffect(() => {
    throw new Error("effect error");
  });
  return null;
}

// Each retry throws again from a passive effect, until React's handling of
// that error fails inside its own commit.
let attempts = 0;
class RetryingBoundary extends Component {
  state = { attempt: 0 };
  static getDerivedStateFromError() {
    attempts += 1;
    return { attempt: attempts };
  }
  render() {
    return createElement(ThrowingEffect, { key: this.state.attempt });
  }
}

function renderInto(element) {
  const container = document.createElement("div");
  act(() => createRoot(container).render(element));
  return container;
}

function leaveReactStuck() {
  renderInto(createElement(RetryingBoundary));
}

// Leaves React stuck without a throw, as code that catches the error does.
function leaveReactStuckQuietly() {
  try {
    leaveReactStuck();
  } catch {
    // Only the state that React is left in matters.
  }
}

function renderParagraph() {
  return renderInto(createElement("p", null, "ok")).textContent;
}

module.exports = {
  leaveReactStuck,
  leaveReactStuckQuietly,
  renderParagraph,
};
