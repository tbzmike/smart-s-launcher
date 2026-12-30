package fr.neamar.kiss.update;

import static org.junit.Assert.*;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.ParcelFileDescriptor;
import android.net.NetworkCapabilities;
import androidx.preference.PreferenceManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.net.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import fr.neamar.kiss.BuildConfig;

@RunWith(AndroidJUnit4.class)
public class AutomaticUpdateDownloadTest {
    @Test public void periodicJobDownloadsVerifiesAndNeverInstalls() throws Exception {
        android.app.Instrumentation i = InstrumentationRegistry.getInstrumentation();
        Context c = i.getTargetContext();
        SharedPreferences options = PreferenceManager.getDefaultSharedPreferences(c);
        SharedPreferences history = c.getSharedPreferences(AppUpdater.PREFS_NAME, Context.MODE_PRIVATE);
        JobScheduler jobs = (JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        options.edit().remove(AppUpdater.PREF_AUTO_DOWNLOAD).putBoolean(PeriodicUpdateCheck.PREF_ENABLED,true).commit();
        history.edit().clear().commit();
        AutomaticUpdateScheduler.cancelQueued(c,false);
        AutomaticUpdateScheduler.clearPartial(c);
        AppUpdater.clearDownloadedFiles(c);
        assertTrue(AutomaticUpdateScheduler.enabled(c));

        File fixture = new File(c.getCacheDir(),"newer.apk");
        try (InputStream in = i.getContext().getAssets().open("newer-update-fixture.apk");
             FileOutputStream out = new FileOutputStream(fixture)) {
            byte[] b = new byte[65536]; int n;
            while ((n=in.read(b))!=-1) out.write(b,0,n);
        }
        String sha=AppUpdater.sha256Of(fixture);
        AppUpdater.ReleaseAsset asset = new AppUpdater.ReleaseAsset(
                AppUpdater.expectedReleaseAssetName(true),
                "https://github.com/tbzmike/smart-s-launcher/releases/download/v3.30.247/SmartSLauncher-debug.apk",
                fixture.length(),sha,"");
        AtomicInteger requests=new AtomicInteger();
        java.util.concurrent.CountDownLatch permitFirstRequest=new java.util.concurrent.CountDownLatch(1);
        final long interruptAt=128*1024;
        AutomaticUpdateTransport.testRelease=asset;
        AutomaticUpdateTransport.fixture = (url) -> new HttpURLConnection(new URL(url)) {
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy(){return false;}
            private int attempt;
            private long resume;
            @Override public int getResponseCode() throws IOException {
                attempt=requests.incrementAndGet();
                if (attempt==1) {
                    try {
                        if (!permitFirstRequest.await(15, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("fixture timeout");
                    } catch (InterruptedException error) { throw new IOException(error); }
                    return 200;
                }
                String range=getRequestProperty("Range");
                if (attempt==2) {
                    assertEquals("bytes="+interruptAt+"-",range);
                    resume=interruptAt;
                    return 206;
                }
                return 200;
            }
            @Override public String getHeaderField(String name) {
                if ("Content-Range".equalsIgnoreCase(name) && attempt==2)
                    return "bytes "+resume+"-"+(fixture.length()-1)+"/"+fixture.length();
                return null;
            }
            @Override public InputStream getInputStream() throws IOException {
                FileInputStream file=new FileInputStream(fixture);
                if (resume>0) file.getChannel().position(resume);
                if (attempt!=1) return file;
                return new FilterInputStream(file) {
                    long bytes;
                    @Override public int read(byte[] buffer,int offset,int length) throws IOException {
                        if (bytes>=interruptAt) throw new IOException("fixture network interruption");
                        int n=super.read(buffer,offset,(int)Math.min(length,interruptAt-bytes));
                        if(n>0) bytes+=n;
                        return n;
                    }
                };
            }
        };
        try {
            options.edit().putBoolean(AppUpdater.PREF_AUTO_DOWNLOAD,false).commit();
            assertFalse(AutomaticUpdateScheduler.enabled(c));
            assertFalse(AutomaticUpdateScheduler.schedule(c, asset));
            assertNull(jobs.getPendingJob(AutomaticUpdateScheduler.DOWNLOAD_JOB_ID));
            options.edit().remove(AppUpdater.PREF_AUTO_DOWNLOAD).commit();
            assertTrue(AutomaticUpdateScheduler.enabled(c));
            assertFalse(AutomaticUpdateScheduler.schedule(c, new AppUpdater.ReleaseAsset(asset.name,
                    asset.downloadUrl.replace("3.30.247",BuildConfig.VERSION_NAME),asset.size,asset.sha256,"")));

            long idleEnd=System.currentTimeMillis()+35000;
            while (AppUpdater.metadataCheckInProgress() && System.currentTimeMillis()<idleEnd) Thread.sleep(100);
            assertFalse(AppUpdater.metadataCheckInProgress());
            // Simulate the persisted status left by a process killed during metadata retrieval;
            // no live check owns this state in the current process.
            AppUpdater.updateFromService(c, AppUpdater.UpdateState.idle().withTransfer(
                    AppUpdater.Phase.CHECKING,"Interrupted previous check",0,0),true);
            PeriodicUpdateCheck.reconcile(c);
            shell("cmd jobscheduler run -f "+c.getPackageName()+" "+PeriodicUpdateCheck.JOB_ID);
            long end=System.currentTimeMillis()+20000;
            JobInfo job=null;
            while(System.currentTimeMillis()<end && job==null) {
                job=jobs.getPendingJob(AutomaticUpdateScheduler.DOWNLOAD_JOB_ID);
                if (job==null && AppUpdater.current(c).phase==AppUpdater.Phase.READY_TO_INSTALL) break;
                Thread.sleep(100);
            }
            assertNotNull("Periodic metadata did not queue a persisted download",job);
            assertTrue(job.isPersisted());
            assertTrue(job.getRequiredNetwork().hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
            permitFirstRequest.countDown();
            shell("cmd jobscheduler run -f "+c.getPackageName()+" "+AutomaticUpdateScheduler.DOWNLOAD_JOB_ID);
            end=System.currentTimeMillis()+25000;
            while(System.currentTimeMillis()<end && (AppUpdater.current(c).phase!=AppUpdater.Phase.PAUSED_SYSTEM
                    || AutomaticUpdateScheduler.running())) Thread.sleep(100);
            assertEquals(AppUpdater.Phase.PAUSED_SYSTEM,AppUpdater.current(c).phase);
            assertEquals(interruptAt,AutomaticUpdateScheduler.partialFile(c).length());
            shell("cmd jobscheduler run -f "+c.getPackageName()+" "+AutomaticUpdateScheduler.DOWNLOAD_JOB_ID);
            end=System.currentTimeMillis()+90000;
            while(System.currentTimeMillis()<end && AppUpdater.current(c).phase!=AppUpdater.Phase.READY_TO_INSTALL) Thread.sleep(200);
            AppUpdater.UpdateState state=AppUpdater.current(c);
            assertEquals(state.message,AppUpdater.Phase.READY_TO_INSTALL,state.phase);
            assertEquals(2,requests.get());
            assertEquals(676,state.candidateVersionCode);
            assertEquals("3.30.247",state.candidateVersionName);
            assertEquals(sha,AppUpdater.sha256Of(UpdateInstaller.finalApk(c)));
            assertTrue(UpdateInstaller.verifyDownloadedApk(c,UpdateInstaller.finalApk(c)).valid);
            assertEquals(675,c.getPackageManager().getPackageInfo(c.getPackageName(),0).versionCode);
            assertEquals("application/vnd.android.package-archive",UpdateInstaller.installIntent(c).getType());
            assertNotNull(UpdateInstaller.installIntent(c).resolveActivity(c.getPackageManager()));
            end=System.currentTimeMillis()+10000;
            while (AutomaticUpdateScheduler.running() && System.currentTimeMillis()<end) Thread.sleep(50);
            assertFalse(AutomaticUpdateScheduler.running());
            // Wrong checksum must never leave a ready APK.
            AppUpdater.clearDownloadedFiles(c);
            history.edit().clear().commit();
            AppUpdater.ReleaseAsset wrong=new AppUpdater.ReleaseAsset(asset.name,asset.downloadUrl,asset.size,"f".repeat(64),"");
            assertTrue(AutomaticUpdateScheduler.schedule(c,wrong));
            shell("cmd jobscheduler run -f "+c.getPackageName()+" "+AutomaticUpdateScheduler.DOWNLOAD_JOB_ID);
            end=System.currentTimeMillis()+90000;
            while(System.currentTimeMillis()<end && AppUpdater.current(c).phase!=AppUpdater.Phase.ERROR) Thread.sleep(200);
            assertEquals(AppUpdater.Phase.ERROR,AppUpdater.current(c).phase);
            assertFalse(UpdateInstaller.finalApk(c).exists());
        } finally {
            permitFirstRequest.countDown();
            AutomaticUpdateTransport.fixture=null;
            AutomaticUpdateTransport.testRelease=null;
            AutomaticUpdateScheduler.cancelQueued(c,false);
            AutomaticUpdateScheduler.clearPartial(c);
            AppUpdater.clearDownloadedFiles(c);
            fixture.delete();
            history.edit().clear().commit();
            options.edit().putBoolean(AppUpdater.PREF_AUTO_DOWNLOAD,false).commit();
        }
    }

    private static void shell(String command) throws IOException {
        ParcelFileDescriptor fd=InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command);
        try(InputStream input=new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            byte[] b=new byte[4096]; while(input.read(b)!=-1){}
        }
    }
}
