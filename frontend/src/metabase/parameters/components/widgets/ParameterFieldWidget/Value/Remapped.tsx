import { Component, type ComponentType } from "react";

import { fetchRemapping } from "metabase/metadata-store";
import { connect } from "metabase/redux";
import type * as Lib from "metabase-lib";

type Remapping = [value: unknown, label: unknown];

interface RemappedOwnProps {
  value?: unknown;
  field?: Lib.ParameterFieldInfo;
  parameter?: { id?: unknown };
  cardId?: unknown;
  dashboardId?: unknown;
  uuid?: unknown;
  token?: unknown;
}

interface RemappedDispatchProps {
  // The connect-bound form of `fetchRemapping`; the thunk resolves to its payload.
  fetchRemapping: (args: {
    parameter?: { id?: unknown };
    value?: unknown;
    field?: Lib.ParameterFieldInfo;
    cardId?: unknown;
    dashboardId?: unknown;
    uuid?: unknown;
    token?: unknown;
  }) => Promise<{ payload?: Remapping } | undefined>;
}

type RemappedClassProps = RemappedOwnProps & RemappedDispatchProps;

const mapDispatchToProps = {
  fetchRemapping,
};

/**
 * @deprecated HOCs are deprecated
 */
// eslint-disable-next-line import/no-default-export -- deprecated usage
export default (ComposedComponent: ComponentType<any>) => {
  class RemappedComponent extends Component<
    RemappedClassProps,
    { remapping: Remapping | null }
  > {
    static displayName =
      "Remapped[" +
      (ComposedComponent.displayName || ComposedComponent.name) +
      "]";

    state: { remapping: Remapping | null } = { remapping: null };
    private requestId = 0;

    componentDidMount() {
      this.fetchRemapping();
    }

    componentDidUpdate(previousProps: RemappedClassProps) {
      if (
        this.props.value !== previousProps.value ||
        this.props.field?.id !== previousProps.field?.id ||
        this.props.parameter?.id !== previousProps.parameter?.id ||
        this.props.cardId !== previousProps.cardId ||
        this.props.dashboardId !== previousProps.dashboardId ||
        this.props.uuid !== previousProps.uuid ||
        this.props.token !== previousProps.token
      ) {
        this.setState({ remapping: null });
        this.fetchRemapping();
      }
    }

    componentWillUnmount() {
      this.requestId++;
    }

    async fetchRemapping() {
      const props = this.props;
      const requestId = ++this.requestId;
      const result = await props.fetchRemapping({
        parameter: props.parameter,
        value: props.value,
        field: props.field,
        cardId: props.cardId,
        dashboardId: props.dashboardId,
        uuid: props.uuid,
        token: props.token,
      });

      const remapping = result?.payload;
      if (remapping != null && requestId === this.requestId) {
        this.setState({ remapping });
      }
    }

    getDisplayValue() {
      const [, remappedLabel] = this.state.remapping ?? [];
      if (remappedLabel != null) {
        return remappedLabel;
      }

      return null;
    }

    render() {
      const { fetchRemapping, ...props } = this.props;
      const displayValue = this.getDisplayValue();

      return <ComposedComponent {...props} displayValue={displayValue} />;
    }
  }

  // connect's class-component prop matching can't see through the dynamic
  // passthrough props, so cast around it and keep the public surface permissive.
  return connect(
    null,
    mapDispatchToProps,
    // Unjustified type cast. FIXME
  )(RemappedComponent as ComponentType<any>) as unknown as ComponentType<any>;
};
