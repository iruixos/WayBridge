package com.iruixos.waybridge;

import java.util.Arrays;

final class InviteArguments {
  private InviteArguments() {}

  static String target(String[] args, boolean listing) {
    return String.join(" ", Arrays.copyOfRange(args, 1, listing ? args.length : args.length - 1));
  }

  // Bukkit replaces just the current argument when a completion is selected.
  static String completion(String fullTarget, String[] args) {
    String completeWords = String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1));
    return completeWords.isEmpty() ? fullTarget : fullTarget.substring(completeWords.length() + 1);
  }
}
