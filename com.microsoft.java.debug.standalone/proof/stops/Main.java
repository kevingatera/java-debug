import shapes.Circle;

public class Main {
    static int twice(int n) {
        return n * 2;
    }

    public static void main(String[] args) throws Exception {
        int total = 0;

        // a comment, no code
        for (int i = 0; i < 3; i++) {
            total += twice(i);
        }
        Runnable later = new Runnable() {
            public void run() {
                System.out.println("anonymous");
            }
        };
        later.run();
        java.util.function.IntUnaryOperator up = n -> {
            return n + 1;
        };
        total = up.applyAsInt(total);
        new Nested().hello();
        new Helper().help();
        Thread other = new Thread(() -> System.out.println("other thread"));
        other.start();
        other.join();
        System.out.println(total + " " + new Circle().area());
    }

    static class Nested {
        void hello() {
            System.out.println("nested");
        }
    }
}

class Helper {
    void help() {
        System.out.println("second top-level class");
    }
}
