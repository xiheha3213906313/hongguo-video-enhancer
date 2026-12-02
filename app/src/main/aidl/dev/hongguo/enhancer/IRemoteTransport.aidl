package dev.hongguo.enhancer;

import android.os.ParcelFileDescriptor;

interface IRemoteTransport {
    ParcelFileDescriptor open();
}
