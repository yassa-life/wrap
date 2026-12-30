package app.wrap.power;
interface IShell {
    void destroy() = 16777114;
    String run(String command) = 1;
    String nextClip(long ms) = 2;
    String hotspot(String op, String mac) = 3;
}
