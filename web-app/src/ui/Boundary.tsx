// A mistake in one screen must not leave a blank page : it is said, and the rest goes on working.
import { Component, type ReactNode } from "react";
import { Empty } from "./kit";

interface Props {
  /** where the application is : going elsewhere tries again */
  at: string;
  className?: string;
  children: ReactNode;
}

export class Boundary extends Component<Props, { failed: boolean; at: string }> {
  state = { failed: false, at: this.props.at };

  static getDerivedStateFromProps(props: Props, state: { at: string }) {
    return state.at === props.at ? null : { failed: false, at: props.at };
  }

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    if (!this.state.failed) return this.props.children;
    return (
      <div className={this.props.className} role="alert">
        <Empty icon="bug" title="This page stopped working">
          <p>Reload it to go on. What you saved is kept.</p>
          <button type="button" className="button primary" onClick={() => window.location.reload()}>
            Reload
          </button>
        </Empty>
      </div>
    );
  }
}
