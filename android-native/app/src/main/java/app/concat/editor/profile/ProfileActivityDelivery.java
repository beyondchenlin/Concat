// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile;

/** A completed application-owned transaction cannot navigate a destroyed activity. */
public final class ProfileActivityDelivery {
    private boolean closed;
    public synchronized void close() { closed=true; }
    public synchronized boolean deliver(boolean finishing,boolean destroyed,Runnable navigation) {
        if(closed||finishing||destroyed)return false;
        navigation.run();return true;
    }
}
