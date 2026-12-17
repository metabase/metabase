// Functions that get key elements in the app
import { dashboardParameterSidebar } from "./e2e-dashboard-helpers";

export const POPOVER_ELEMENT =
  ".popover[data-state~='visible'],[data-element-id=mantine-popover]";

export function popover({ testId, skipVisibilityCheck = false } = {}) {
  const selector = `${POPOVER_ELEMENT}${testId ? `[data-testid=${testId}]` : ""}`;

  if (skipVisibilityCheck) {
    return cy.get(selector);
  }

  return cy.get(selector).filter(":visible").should("be.visible");
}

const HOVERCARD_ELEMENT =
  ".mb-mantine-HoverCard-dropdown[role='dialog']:visible";

export function hovercard() {
  cy.get(HOVERCARD_ELEMENT, { timeout: 6000 }).should("be.visible");
  return cy.get(HOVERCARD_ELEMENT);
}

export function main() {
  return cy.get("main");
}

export function menu() {
  return cy.findByRole("menu");
}

export function modal(options = {}) {
  return cy.get("[role='dialog'][aria-modal='true']", options);
}

export function tooltip() {
  return cy.get(".mb-mantine-Tooltip-tooltip, [role='tooltip']");
}

export function selectDropdown() {
  return popover().findByRole("listbox");
}

export function miniPicker() {
  return cy.findByTestId("mini-picker");
}

export function miniPickerBrowseAll() {
  return miniPicker().findByText("Browse all");
}

export function miniPickerHeader() {
  return cy.findByTestId("mini-picker-header");
}

export function entityPickerModal() {
  return cy.findByTestId("entity-picker-modal");
}

export function entityPickerModalLevel(level) {
  return cy.findByTestId(`item-picker-level-${level}`);
}

/**
 *
 * @param {number} level
 * @param {string | RegExp} name
 */
export function entityPickerModalItem(level, name) {
  return (
    entityPickerModalLevel(level)
      // in the recents and search results, the items look like: [collection name] [parent collection name]
      // which makes matching difficult as you may inadvertently match the parent collection name
      // so we ignore the parent collection name by ignoring data-testid="picker-item-location"
      .findByText(name, { ignore: '[data-testid="picker-item-location"]' })
      .parents("a")
  );
}

export function entityPickerModalTab(name) {
  if (typeof name === "string") {
    return cy.findAllByRole("tab").filter(`:contains(${name})`);
  } else {
    return cy.findAllByRole("tab").first().parent().findByText(name);
  }
}

// displays at least these tabs:
export function shouldDisplayTabs(tabs) {
  tabs.forEach((tab) => {
    entityPickerModalTab(tab).should("exist");
  });
}

export function tabsShouldBe(selected, tabs) {
  cy.log(tabs);
  cy.findAllByRole("tab").should("have.length", tabs.length);
  tabs.forEach((tab) => {
    if (tab === selected) {
      entityPickerModalTab(tab).and("have.attr", "aria-selected", "true");
    } else {
      entityPickerModalTab(tab).should("exist");
    }
  });
}

export function collectionOnTheGoModal() {
  return cy.findByTestId("create-collection-on-the-go");
}

export function sidebar() {
  return cy.get("main aside");
}

export function rightSidebar() {
  return cy.findByTestId("sidebar-right");
}

export function leftSidebar() {
  return cy.findByTestId("sidebar-left");
}

export function sidesheet() {
  return cy.findByTestId("sidesheet");
}

export function navigationSidebar() {
  return cy.findByTestId("main-navbar-root");
}

export function assertNavigationSidebarItemSelected(name, value = "true") {
  navigationSidebar()
    .findByRole("treeitem", { name })
    .should("have.attr", "aria-selected", value);
}

export function assertNavigationSidebarBookmarkSelected(name, value = "true") {
  navigationSidebar()
    .findByRole("section", { name: "Bookmarks" })
    .findByRole("listitem", { name })
    .should("have.attr", "aria-selected", value);
}

export function appBar() {
  return cy.findByLabelText("Navigation bar");
}

export function openNavigationSidebar() {
  setNavigationSidebarOpen(true);
  navigationSidebar().should("be.visible");
}

/**
 * Close the main navigation sidebar by clicking the app bar toggle, if it's open.
 *
 * The navbar stays open until the user closes it, but most specs were written
 * for the full-width layout of questions, dashboards and documents, so the
 * shared `visit*` helpers call this after loading those pages.
 */
export function closeNavigationSidebar() {
  setNavigationSidebarOpen(false);
  navigationSidebar().should("not.be.visible");
}

// The toggle flips the navbar, so only click it when the navbar is in the
// wrong state. Re-check after acting in case the state changed under us (small
// screens collapse the navbar on navigation) and try again if it did.
function setNavigationSidebarOpen(isOpen, attempt = 0) {
  const MAX_ATTEMPTS = 5;
  navigationSidebar().then(($nav) => {
    if ($nav.is(":visible") !== isOpen) {
      // Not `appBar()`: its "Navigation bar" label is translated, and the
      // visit helpers call this in specs that run in other locales.
      cy.findByTestId("app-bar").findByTestId("sidebar-toggle").click();
    }
  });
  navigationSidebar().then(($nav) => {
    if ($nav.is(":visible") !== isOpen && attempt < MAX_ATTEMPTS) {
      setNavigationSidebarOpen(isOpen, attempt + 1);
    }
  });
}

export function browseDatabases() {
  return navigationSidebar().findByLabelText("Browse databases");
}

export function notificationList() {
  return cy.findByRole("list", { name: "undo-list" });
}

/**
 * Get the `fieldset` HTML element that we use as a filter widget container.
 *
 * @param {Object} options
 * @param {boolean} [options.isEditing] - whether dashboard editing mode is enabled
 * @param {string} [options.name] - the name of the filter widget to get
 *
 * @returns HTMLFieldSetElement
 *
 * @example
 * // Simple SQL filter widget (works for "Text" and "Number" SQL variable types)
 * filterWidget().type("123");
 *
 * @example
 * // Filter widget that opens some other type of a filter picker (search, dropdown, input)
 * filterWidget()
 *  .contains("Search")
 *  .click();
 *
 * @todo Add the ability to choose between multiple widgets using their index.
 * @todo Add the ability to alias the chosen filter widget.
 * @todo Extract into a separate helper file.
 */
export function filterWidget({ isEditing = false, name = null } = {}) {
  const selector = isEditing ? "editing-parameter-widget" : "parameter-widget";

  return name != null
    ? cy.findAllByTestId(selector).filter(`:contains(${name})`)
    : cy.findAllByTestId(selector);
}

export function clearFilterWidget(index = 0) {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return filterWidget().eq(index).icon("close").click();
}

export function resetFilterWidgetToDefault(index = 0) {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return filterWidget().eq(index).icon("revert").click();
}

export function setFilterWidgetValue(
  value,
  targetPlaceholder,
  { buttonLabel = "Update filter" } = {},
) {
  filterWidget().eq(0).click();
  popover()
    .first()
    .within(() => {
      removeFieldValuesValue(0);
      if (value) {
        cy.findByPlaceholderText(targetPlaceholder).type(value).blur();
      }
      cy.button(buttonLabel).click({ force: true });
    });
}

export function toggleFilterWidgetValues(
  values = [],
  { buttonLabel = "Add filter" } = {},
) {
  filterWidget().eq(0).click();

  popover().within(() => {
    values.forEach((value) => cy.findByText(value).click());
    cy.button(buttonLabel).click();
  });
}

/**
 * Moves a dashboard filter to a dashcard / top nav
 * (it must be in 'editing' mode prior to that)
 */
export function moveDashboardFilter(destination, { showFilter = false } = {}) {
  dashboardParameterSidebar().findByPlaceholderText("Move filter").click();
  popover().findByText(destination).click();
  if (showFilter) {
    undoToast().button("Show filter").click();
  }
}

export const openQuestionActions = (action) => {
  cy.findByTestId("qb-header-action-panel").icon("ellipsis").click();

  if (action) {
    popover().findByText(action).click();
  }
};

export const collectionTable = () => {
  return cy.findByTestId("collection-table");
};

export const queryBuilderHeader = () => {
  return cy.findByTestId("qb-header");
};

export const queryBuilderFiltersPanel = () => {
  return cy.findByTestId("qb-filters-panel");
};

export const queryBuilderFooter = () => {
  return cy.findByTestId("view-footer");
};

export const queryVisualizationRoot = () => {
  return cy.findByTestId("query-visualization-root");
};

export const closeQuestionActions = () => {
  queryBuilderHeader().click();
};

export const questionInfoButton = () => {
  return cy.findByTestId("qb-header-info-button");
};

/** Opens the question info sidesheet */
export const openQuestionInfoSidesheet = () => {
  questionInfoButton().click();
  return sidesheet();
};

export const undo = () => {
  cy.findByTestId("toast-undo").findByText("Undo").click();
};

export const getDraggableElements = () => {
  return cy.findAllByTestId(/draggable-item/);
};

/**
 * Moves an element within a dnd-kit sortable list from one position to another.
 *
 * @param {string | RegExp} dataTestId - The data-testid pattern to match list elements
 * @param {Object} options
 * @param {number} options.startIndex - The index of the element to drag
 * @param {number} options.dropIndex - The index where the element should be dropped
 * @param {boolean} [options.useMouseEvents=false] - Use mouse events instead of pointer events (for components using MouseSensor)
 * @param {Function} [options.onBeforeDragEnd] - Optional callback executed before releasing the drag
 */
export const moveDnDKitListElement = (
  dataTestId,
  {
    startIndex,
    dropIndex,
    onBeforeDragEnd = () => {},
    useMouseEvents = false,
  } = {},
) => {
  const selector = new RegExp(dataTestId);
  const getElement = () =>
    cy.findAllByTestId(selector).should("have.length.gt", 1).eq(startIndex);

  const getCenter = ($el) => {
    const { x, y, width, height } = $el.getBoundingClientRect();

    return { clientX: x + width / 2, clientY: y + height / 2 };
  };

  cy.findAllByTestId(selector).then(($all) => {
    const dragEl = $all.get(startIndex);
    const dropEl = $all.get(dropIndex);
    const dragPoint = getCenter(dragEl);
    const dropPoint = getCenter(dropEl);

    moveDnDKitElementByGetter(getElement, {
      vertical: dropPoint.clientY - dragPoint.clientY,
      horizontal: dropPoint.clientX - dragPoint.clientX,
      useMouseEvents,
      onBeforeDragEnd,
    });
  });
};

/**
 * Moves a dnd-kit draggable element by a specified offset using a Cypress alias.
 *
 * @param {string} alias - The Cypress alias for the element to drag (e.g., "@dragElement")
 * @param {Object} options
 * @param {number} [options.horizontal=0] - Horizontal distance to move in pixels
 * @param {number} [options.vertical=0] - Vertical distance to move in pixels
 * @param {boolean} [options.useMouseEvents=false] - Use mouse events instead of pointer events (for components using MouseSensor)
 * @param {"reorder" | "resize" | "none"} [options.effect="reorder"] - What the drag does.
 *   "reorder": the element goes over another drop target. "resize": there is no drop target, and the element follows
 *   the pointer. "none": the drag must not start.
 * @param {Function} [options.onBeforeDragEnd] - Optional callback executed before releasing the drag
 */
export const moveDnDKitElementByAlias = (alias, options) => {
  // This function queries alias before triggering every event to avoid running into "element was removed from the DOM"
  // error caused by node remounting https://on.cypress.io/element-has-detached-from-dom
  const getElement = () => cy.get(alias);
  return moveDnDKitElementByGetter(getElement, options);
};

/**
 * Moves a dnd-kit draggable element by a specified offset using a function that returns the element.
 *
 * @param {() => Cypress.Chainable} getElement - A function that returns the element to drag
 * @param {Object} options
 * @param {number} [options.horizontal=0] - Horizontal distance to move in pixels
 * @param {number} [options.vertical=0] - Vertical distance to move in pixels
 * @param {boolean} [options.useMouseEvents=false] - Use mouse events instead of pointer events (for components using MouseSensor)
 * @param {"reorder" | "resize" | "none"} [options.effect="reorder"] - What the drag does.
 *   "reorder": the element goes over another drop target. "resize": there is no drop target, and the element follows
 *   the pointer. "none": the drag must not start.
 * @param {Function} [options.onBeforeDragEnd] - Optional callback executed before releasing the drag
 */
const moveDnDKitElementByGetter = (
  getElement,
  {
    horizontal = 0,
    vertical = 0,
    useMouseEvents = false,
    effect = "reorder",
    onBeforeDragEnd = () => {},
  } = {},
) => {
  const down = useMouseEvents ? "mousedown" : "pointerdown";
  const move = useMouseEvents ? "mousemove" : "pointermove";
  const up = useMouseEvents ? "mouseup" : "pointerup";
  const eventOptions = {
    force: true,
    button: 0,
    ...(useMouseEvents
      ? { eventConstructor: "MouseEvent" }
      : { isPrimary: true }),
  };
  const announcements = recordDnDKitAnnouncements();

  const moveTo = (x, y) => {
    if (effect !== "resize") {
      getElement().trigger(move, x, y, eventOptions);
      return;
    }

    // Event coordinates are relative to the element, so the next event must
    // wait until the element is at its new position
    getElement().then(([element]) => {
      const { left, top } = element.getBoundingClientRect();

      getElement().trigger(move, x, y, eventOptions);
      getElement().should(([element]) => {
        const rect = element.getBoundingClientRect();
        expect(
          rect.left !== left || rect.top !== top,
          "the dragged element follows the pointer",
        ).to.equal(true);
      });
    });
  };

  announcements.start();
  getElement().trigger(down, 0, 0, eventOptions);

  // This initial move needs to be greater than the activation constraint
  // of the sensor
  moveTo(20, 20);

  if (effect !== "none") {
    announcements.shouldInclude("the drag starts", isDragStart);
  }

  moveTo(horizontal, vertical);

  if (effect === "reorder") {
    announcements.shouldInclude(
      "the dragged element is over another drop target",
      isOverAnotherDropTarget,
    );
  }

  onBeforeDragEnd();

  cy.document().trigger(up, eventOptions);
  waitForDnDKitClickGuardRemoval();

  if (effect === "none") {
    announcements.shouldNotInclude("the drag does not start", isDragStart);
  }

  announcements.stop();
};

const isDragStart = (announcement) =>
  announcement.startsWith("Picked up draggable item");

const isOverAnotherDropTarget = (announcement) => {
  const [, activeId, overId] =
    announcement.match(
      /^Draggable item (.*) was moved over droppable area (.*)\.$/s,
    ) ?? [];

  return overId !== undefined && overId !== activeId;
};

/**
 * Records the messages that dnd-kit writes for screen readers during a drag.
 * One message can replace another faster than Cypress retries, so a check of the current text can miss it.
 */
const recordDnDKitAnnouncements = () => {
  const announcements = new Set();
  const observers = [];

  const record = ({ target, oldValue }) => {
    const element =
      target.nodeType === Node.ELEMENT_NODE ? target : target.parentElement;
    const liveRegion = element?.closest("[id^=DndLiveRegion]");

    if (liveRegion) {
      announcements.add(oldValue ?? "");
      announcements.add(liveRegion.textContent);
    }
  };

  return {
    start: () =>
      cy.document().then((doc) => {
        const observer = new doc.defaultView.MutationObserver((mutations) =>
          mutations.forEach(record),
        );
        observer.observe(doc.body, {
          subtree: true,
          childList: true,
          characterData: true,
          characterDataOldValue: true,
        });
        observers.push(observer);
      }),
    stop: () =>
      cy.document().then(() => {
        observers.forEach((observer) => observer.disconnect());
      }),
    shouldInclude: (message, predicate) =>
      cy.document().should(() => {
        expect([...announcements].some(predicate), message).to.equal(true);
      }),
    shouldNotInclude: (message, predicate) =>
      cy.document().then(() => {
        expect([...announcements].some(predicate), message).to.equal(false);
      }),
  };
};

/**
 * After a drop, dnd-kit stops the propagation of each document click for 50 ms, so a click in that window never
 * reaches React. This sends clicks to the root element until one arrives. They do not bubble, so the app ignores them.
 */
const waitForDnDKitClickGuardRemoval = () => {
  cy.document().should((doc) => {
    const root = doc.documentElement;
    const receivedClicks = [];
    const handleClick = (event) => receivedClicks.push(event);

    root.addEventListener("click", handleClick);
    root.dispatchEvent(new doc.defaultView.MouseEvent("click"));
    root.removeEventListener("click", handleClick);

    expect(receivedClicks, "clicks that pass the dnd-kit guard").to.have.length(
      1,
    );
  });
};

export const queryBuilderMain = () => {
  return cy.findByTestId("query-builder-main");
};

export const dashboardParametersContainer = () => {
  return cy.findByTestId("dashboard-parameters-widget-container");
};

export const editingDashboardParametersContainer = () => {
  return cy.findByTestId("edit-dashboard-parameters-widget-container");
};

export const undoToast = (options = {}) => {
  return cy.findByTestId("toast-undo", options);
};

export const undoToastList = () => {
  return cy.findAllByTestId("toast-undo");
};

export const undoToastListContainer = () => {
  return cy.findByTestId("undo-list");
};

export function dashboardCards() {
  return cy.get("[data-element-id=dashboard-cards-container]");
}

export function tableInteractive() {
  return cy.findByTestId("table-root");
}

export function tableInteractiveBody() {
  return cy.findByTestId("table-body");
}

export function tableInteractiveHeader() {
  return cy.findByTestId("table-header");
}

export function tableInteractiveFooter() {
  return cy.findByTestId("table-footer");
}

export function resizeTableColumn(columnId, moveX, elementIndex = 0) {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  cy.findAllByTestId(`resize-handle-${columnId}`)
    .eq(elementIndex)
    .trigger("mousedown", {
      button: 0,
      clientX: 0,
      clientY: 0,
    });

  cy.get("body")
    .trigger("mousemove", {
      clientX: moveX,
      clientY: 0,
    })
    // UI requires time to update, causes flakiness without the delay
    .wait(100)
    .trigger("mouseup", {
      button: 0,
      clientX: moveX,
      clientY: 0,
    });
}

export function openObjectDetail(rowIndex) {
  cy.get(`[data-index=${rowIndex}]`)
    .realHover({ scrollBehavior: false })
    .findByTestId("detail-shortcut")
    .should("be.visible")
    .click({ force: true });
}

export function tableInteractiveScrollContainer() {
  return cy.findByTestId("table-scroll-container");
}

export function assertTableRowsCount(value) {
  if (value > 0) {
    // Ensure table some rows are rendered although due to virtualization we can't rely on their count
    tableInteractiveBody().findAllByRole("row").should("not.be.empty");
  }
  tableInteractive().should("have.attr", "data-rows-count", String(value));
}

export function lastTableRow() {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return tableInteractiveScrollContainer()
    .scrollTo("bottomLeft")
    .findAllByRole("row")
    .last();
}

export function assertRowHeight(index, height) {
  tableInteractive()
    .find(`[data-index=${index}]`)
    .should("exist")
    .should("have.css", "height", `${height}px`);
}

export function tableAllFieldsHiddenImage() {
  return cy.findByTestId("Table-all-fields-hidden-image");
}

export function tableHeaderColumn(
  headerString,
  { scrollIntoView = true } = {},
) {
  if (scrollIntoView) {
    // Apply horizontal scroll offset when targeting columns to prevent the sticky 'Object detail' column
    // from obscuring the target column in the viewport
    const objectDetailOffset = 50;
    tableInteractiveHeader()
      .findByText(headerString)
      .scrollIntoView({ offset: { left: -objectDetailOffset } });
  }

  return tableInteractiveHeader().findByText(headerString);
}

export function tableHeaderClick(headerString) {
  tableHeaderColumn(headerString).click();
}

export function clickActionsPopover({ skipVisibilityCheck = false } = {}) {
  return popover({ testId: "click-actions-popover", skipVisibilityCheck });
}

/**
 * @param {Object} params
 * @param {string[]} params.columns
 * @param {string[][]} [params.firstRows=[]]
 */
export function assertTableData({ columns, firstRows = [] }) {
  tableInteractive()
    .findAllByTestId("header-cell")
    .should("have.length", columns.length);

  columns.forEach((column, index) => {
    // eslint-disable-next-line metabase/no-unsafe-element-filtering
    tableInteractive()
      .findAllByTestId("header-cell")
      .eq(index)
      .should("have.text", column);
  });

  firstRows.forEach((row, rowIndex) => {
    row.forEach((cell, cellIndex) => {
      // eslint-disable-next-line metabase/no-unsafe-element-filtering
      tableInteractiveBody()
        .findAllByTestId("cell-data")
        .eq(columns.length * rowIndex + cellIndex)
        .should("have.text", cell);
    });
  });
}

/**
 * selects the global new button
 * @param {*} menuItem optional, if provided, will click the New button and return the menu item with the text provided
 * @returns
 */
export function newButton(menuItem = undefined) {
  if (menuItem) {
    cy.findByTestId("app-bar").button("New").click();
    return popover().findByText(menuItem);
  }

  return cy.findByTestId("app-bar").button("New");
}

export function multiSelectInput(filter = ":eq(0)") {
  return cy.findByRole("combobox").filter(filter).get("input").first();
}

export function multiAutocompleteInput(filter = ":eq(0)") {
  return cy.findAllByRole("combobox").filter(filter).get("input").first();
}

export function fieldValuesCombobox() {
  return cy.findByRole("combobox");
}

export function fieldValuesTextbox() {
  return cy.findByRole("textbox");
}

export function fieldValuesValue(index) {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return cy.findAllByTestId("token-field").eq(index);
}

export function removeFieldValuesValue(index) {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return cy
    .findAllByTestId("token-field")
    .findAllByLabelText("Remove")
    .eq(index)
    .click();
}

export function multiAutocompleteValue(index, filter = ":eq(0)") {
  // eslint-disable-next-line metabase/no-unsafe-element-filtering
  return cy
    .findAllByRole("combobox")
    .filter(filter)
    .siblings("[data-with-remove]")
    .eq(index);
}

export function removeMultiAutocompleteValue(index, filter) {
  return multiAutocompleteValue(index, filter)
    .findByRole("button", { hidden: true })
    .click();
}

export function repeatAssertion(assertFn, timeout = 4000, interval = 400) {
  if (timeout <= 0) {
    return;
  }
  assertFn();

  cy.wait(interval);
  repeatAssertion(assertFn, timeout - interval, interval);
}

export function mapPinIcon() {
  return cy.get(".leaflet-marker-icon");
}

export function waitForLoaderToBeRemoved() {
  cy.findByTestId("loading-indicator").should("not.exist");
}

export function getUniqueTableColumnValues(columnName) {
  const values = [];

  tableInteractiveBody().within(() => {
    cy.get(`[data-column-id="${columnName}"]`)
      .each(($item) => values.push($item.text()))
      .then(() => {
        cy.wrap(Array.from(new Set(values))).as("items");
      });
  });

  return cy.get("@items");
}

export function ensureParameterColumnValue({ columnName, columnValue }) {
  tableInteractiveBody().within(() => {
    cy.get(`[data-column-id="${columnName}"]`).should(($cells) => {
      $cells.each((i, cell) => {
        expect(cell).to.have.text(columnValue);
      });
    });
  });
}

export function getProfileLink() {
  return cy.findByTestId("app-switcher-target");
}

export const mainAppLinkText = "Main app";
export const dataStudioAppLinkText = "Data studio";
export const adminAppLinkText = "Admin";

export function goToMainApp() {
  getProfileLink().click();
  popover().findByText(mainAppLinkText).click();
}

export function goToAdmin() {
  getProfileLink().click();
  popover().findByText(adminAppLinkText).click();
}

export function goToDataStudio() {
  getProfileLink().click();
  popover().findByText(dataStudioAppLinkText).click();
}

export function goToProfile() {
  getProfileLink().click();
  popover().findByTestId("mode-switcher-profile-link").click();
}

export function getHelpSubmenu() {
  return cy.findByTestId("help-submenu");
}
