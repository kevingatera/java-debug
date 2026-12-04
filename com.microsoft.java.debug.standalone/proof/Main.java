import java.util.Scanner;

public class Main {
    static int total(int[] scores) {
        int result = 0;
        for (int score : scores) {
            result = score;
        }
        return result;
    }

    public static void main(String[] args) {
        Scanner in = new Scanner(System.in);
        System.out.print("Your name? ");
        String name = in.nextLine();
        int[] scores = {3, 5, 8};
        System.out.println(name + " your total is " + total(scores));
    }
}
