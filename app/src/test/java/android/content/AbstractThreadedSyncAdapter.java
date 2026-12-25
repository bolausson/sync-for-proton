package android.content;

import android.accounts.Account;
import android.os.Bundle;

/** Stand-in for unit tests, whose android.jar has no bodies: keeps the Context, so that a sync adapter's own helpers run (HeaderRouteTest). */
public abstract class AbstractThreadedSyncAdapter {
    private final Context context;

    public AbstractThreadedSyncAdapter(Context context, boolean autoInitialize) { this(context, autoInitialize, false); }
    public AbstractThreadedSyncAdapter(Context context, boolean autoInitialize, boolean allowParallelSyncs) { this.context = context; }

    public Context getContext() { return context; }
    public final android.os.IBinder getSyncAdapterBinder() { return null; }
    public abstract void onPerformSync(Account account, Bundle extras, String authority, ContentProviderClient provider, SyncResult syncResult);
    public void onSecurityException(Account account, Bundle extras, String authority, SyncResult syncResult) { }
    public void onSyncCanceled() { }
    public void onSyncCanceled(Thread thread) { }
}
