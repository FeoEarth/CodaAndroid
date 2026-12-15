// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda;

import android.os.ParcelFileDescriptor;
import org.feoearth.coda.ICodaHost;

oneway interface ICodaService {
    void dispatch(ICodaHost owner, String operation, int length, in byte[] small, in ParcelFileDescriptor pipe);
    void release(ICodaHost owner);
}
