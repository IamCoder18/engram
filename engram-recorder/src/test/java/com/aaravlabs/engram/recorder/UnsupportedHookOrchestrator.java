package com.aaravlabs.engram.recorder;

import com.aaravlabs.synapse.PublishListener;

/**
 * A hook-aware orchestrator that refuses the hook, standing in for a Synapse
 * build (or wrapper) whose {@code addPublishListener} is the interface
 * default that throws.
 *
 * <p>This reproduces the runtime case {@code PublishListenerCapture} must
 * survive on a real robot: the {@code PublishListener} type is on the
 * classpath, but the live orchestrator cannot accept a listener.
 * {@code tryAttach} must return null so selection falls back to the
 * decorator, and a forced {@code "publish-listener"} strategy must fail
 * loudly rather than record nothing.
 */
final class UnsupportedHookOrchestrator extends HookOrchestrator {

    @Override
    public void addPublishListener(PublishListener listener) {
        throw new UnsupportedOperationException(
                "publish listeners are not supported by this orchestrator");
    }

    @Override
    public void removePublishListener(PublishListener listener) {
        // no-op, matching the interface default: cleanup is always safe
    }
}
