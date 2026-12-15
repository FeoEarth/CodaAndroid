// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda;

import android.os.ParcelFileDescriptor;

// A fresh callback capability for one turn. No source identity or privileges are accepted.
oneway interface ILxReply {
    void complete(int status, int length, in byte[] small, in ParcelFileDescriptor pipe);
}
