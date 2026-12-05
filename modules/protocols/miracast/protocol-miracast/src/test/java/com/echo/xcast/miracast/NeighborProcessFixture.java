package com.echo.xcast.miracast;

/** Standalone subprocess exercises real pipe limits and process cleanup without Android's ip binary. */
public final class NeighborProcessFixture {
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "large":
                System.out.print("x".repeat(60 * 1024));
                break;
            case "oversize":
                System.out.print("x".repeat(70 * 1024));
                break;
            case "failure":
                System.out.print("partial output");
                System.exit(1);
                break;
            case "hang":
                System.out.print("partial output");
                System.out.flush();
                Thread.sleep(60000);
                break;
            case "monitor":
                System.out.println("192.168.1.1 dev wlan0 lladdr a0:11:22:33:44:55 REACHABLE");
                System.out.println("fe80::1 dev p2p0 lladdr a0:11:22:33:44:55 REACHABLE");
                System.out.println("192.168.88.2 dev p2p0 lladdr a0:11:22:33:44:55 REACHABLE");
                System.out.println("Deleted 192.168.88.2 dev p2p0 lladdr a0:11:22:33:44:55 STALE");
                System.out.flush();
                Thread.sleep(60000);
                break;
            default:
                throw new IllegalArgumentException(args[0]);
        }
    }
}
