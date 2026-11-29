// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile;

import java.util.concurrent.Callable;
import java.util.function.Predicate;

/** Application-process lifetime, never Activity lifetime. Recovery does not seal the gate. */
public final class ProfileProcessGate<T> {
    private volatile T ready;
    public T ready() { return ready; }
    public synchronized T prepare(Callable<T> work,Predicate<T> isReady) throws Exception {
        if (ready!=null) return ready;
        T result=work.call();
        if (isReady.test(result)) ready=result;
        return result;
    }
}
