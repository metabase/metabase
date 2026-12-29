import { popover, queryBuilderFiltersPanel } from "./e2e-ui-elements-helpers";

export const getFilterPillText = (pill: HTMLElement) =>
  Array.from(pill.firstElementChild?.children ?? [], (part) => part.textContent)
    .filter(Boolean)
    .join(" ");

/**
 * Finds the pills of the filter bar by what they read, with a space between the column, the operator and the values,
 * e.g. `Total > 20`, `Category is Gizmo`, `Created At in previous 30 days`.
 */
export const filterPill = (text: string | RegExp) =>
  cy.findAllByTestId("filter-pill").filter((_index, pill) => {
    const pillText = getFilterPillText(pill);
    return typeof text === "string" ? pillText === text : text.test(pillText);
  });

/**
 * Puts the caret into the filter bar of the query builder header, showing the bar first if it is hidden.
 * The list of columns opens.
 */
export const focusFilterBar = () => {
  cy.findByTestId("filters-visibility-control").then(($button) => {
    if ($button.attr("data-expanded") !== "true") {
      cy.wrap($button).click();
    }
  });
  queryBuilderFiltersPanel().find(".ProseMirror").focus();
};

type FilterBarFilter = {
  column: string;
  operator?: string;
  values?: string[];
  options?: string[];
};

/**
 * Adds a filter in a focused filter bar: picks the column and the operator in the list, then types the values,
 * or checks the options of a list of values. Leave out the operator, the values and the options for the items that
 * become a filter at once, like a segment or a date shortcut. A column name found in several groups picks the first
 * group, the table of the stage. The bar loses focus at the end, so its list closes.
 */
export const addFilterBarFilter = ({
  column,
  operator,
  values = [],
  options = [],
}: FilterBarFilter) => {
  popover().findAllByText(column).first().click();
  if (operator) {
    popover().findByText(operator).click();
  }
  options.forEach((option) => {
    popover().findByRole("option", { name: option }).click();
  });
  values.forEach((value, index) => {
    cy.realType(value);
    if (index < values.length - 1) {
      cy.realPress("Tab");
    }
  });
  if (values.length > 0 || options.length > 0) {
    cy.realPress("Enter");
  }
  blurFilterBar();
};

/**
 * Takes the focus out of the filter bar, which closes its list.
 */
export const blurFilterBar = () => {
  cy.focused().blur();
};

/**
 * Starts editing the part of a pill that reads `part`, e.g. the value `20` of `Total > 20`, putting the caret at its end.
 */
export const editFilterPillPart = (pill: string | RegExp, part: string) => {
  filterPill(pill).findByText(part).click();
};
