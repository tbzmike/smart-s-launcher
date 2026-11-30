package fr.neamar.kiss.freeform;

/** No Android runtime required. Tests the exact helper used in the root bridge. */
public final class FullscreenConfigRetentionHostTest {
    public static final class Token {}
    public static final class Tx {
        int width, height, smallest, calls;
        Token token;
        public void setScreenSizeDp(Token t, int w, int h) { token=t; width=w; height=h; calls++; }
        public void setSmallestScreenWidthDp(Token t, int s) { if(token!=t)throw new AssertionError(); smallest=s; calls++; }
    }
    public static final class MissingApi {
        int calls;
        public void setScreenSizeDp(Token t,int w,int h){calls++;}
    }
    private static void check(boolean pass){if(!pass)throw new AssertionError();}
    public static void main(String[] args) throws Exception {
        Token token=new Token(); Tx tx=new Tx();
        FullscreenConfigRetention.write(Tx.class,Token.class,tx,token,393,873,393);
        check(tx.width==393&&tx.height==873&&tx.smallest==393&&tx.token==token&&tx.calls==2);
        FullscreenConfigRetention.write(Tx.class,Token.class,tx,token,0,0,0);
        check(tx.width==0&&tx.height==0&&tx.smallest==0&&tx.calls==4);
        try { FullscreenConfigRetention.write(Tx.class,Token.class,tx,token,393,0,393); throw new AssertionError(); }
        catch(IllegalArgumentException expected){check(tx.calls==4);}
        MissingApi unsupported=new MissingApi();
        try { FullscreenConfigRetention.write(MissingApi.class,Token.class,unsupported,token,393,873,393); throw new AssertionError(); }
        catch(NoSuchMethodException expected){check(unsupported.calls==0);}
        check(FullscreenConfigRetention.needsLaunch(0,8));
        check(!FullscreenConfigRetention.needsLaunch(8,8));
        check(FullscreenConfigRetention.needsLaunch(8,0));
        check(FullscreenConfigRetention.needsLaunch(0,0));
        for (String action : new String[]{"minimize","restore","restorePinned","maximize","resize","resizePinned",
                "focus","focusPinned","unpin","back","close","switchFullscreen","closeFullscreen","liveBack",
                "clearLiveConfig","parkFullscreenLive","live"}) {
            String base=action+" 0 42 com.test/.Activity 0 0 100 100";
            check(FullscreenConfigRetention.validOperationArguments((base+FullscreenConfigRetention.restoreConfigSuffix(false)).split(" ")));
            boolean restore=action.equals("restore")||action.equals("restorePinned")||action.equals("maximize")||action.equals("switchFullscreen");
            check(FullscreenConfigRetention.validOperationArguments((base+FullscreenConfigRetention.restoreConfigSuffix(true)).split(" "))==restore);
            check(!FullscreenConfigRetention.validOperationArguments((base+" 0").split(" ")));
            check(!FullscreenConfigRetention.validOperationArguments((base+" 1 1").split(" ")));
            check(!FullscreenConfigRetention.validOperationArguments((action+" 0 42 com.test/.Activity 0 0 100").split(" ")));
        }
        System.out.println("PASS: exact metrics, reset, invalid input, unsupported API atomic preparation, four launch-route checks and 85 protocol checks");
    }
}
