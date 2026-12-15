// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda;

import android.os.ParcelFileDescriptor;
import org.feoearth.coda.ILxReply;

oneway interface ILxService {
    void execute(long session, long deadlineNs, String operation, String metadata,
                 int length, in byte[] small, in ParcelFileDescriptor pipe, ILxReply reply);
    void release(long session);
    // Disabled recording always uses the original transaction, even on a warm binding.
    void executeTraced(long session, long deadlineNs, String operation, String metadata,
                       int length, in byte[] small, in ParcelFileDescriptor pipe, ILxReply reply, String trace);
}
