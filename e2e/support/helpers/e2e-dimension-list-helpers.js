function getDimensions(isSelected) {
  if (typeof isSelected === "undefined") {
    return cy.findAllByTestId("dimension-list-item");
  }

  return cy.get(
    `[data-testid="dimension-list-item"][aria-selected="${isSelected}"]`,
  );
}

export function getDimensionByName({ name, index = 0, isSelected }) {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return getDimensions(isSelected).filter(`:contains("${name}")`).eq(index);
}
