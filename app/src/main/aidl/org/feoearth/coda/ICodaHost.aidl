// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda;

import android.os.ParcelFileDescriptor;
import org.feoearth.coda.ILxReply;

// One callback capability per live plugin. No script-supplied identity.
oneway interface ICodaHost {
    void request(String method, int sequence, int length, in byte[] small,
                 in ParcelFileDescriptor pipe, ILxReply reply);
    void failed(String code);
}
