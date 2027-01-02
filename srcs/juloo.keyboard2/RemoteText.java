package juloo.keyboard2;

import android.view.KeyEvent;

/** A bounded, in-memory view of edits made through this keyboard. The RDP
    client may discard its input buffer between any two keystrokes. */
final class RemoteText
{
  private static final int LIMIT = CurrentlyTypedWord.CONTEXT_LENGTH * 2;
  final StringBuilder text = new StringBuilder();
  int cursor;
  String initial_context;
  private boolean clipped_start, clipped_end;
  // A client may still echo part of the text we have just erased. Keep
  // one bounded pre-delete snapshot, never a history of input events.
  private String before_backspace;
  private int kept;

  RemoteText(CharSequence word, int relative, String context)
  {
    initial_context = context;
    text.append(word);
    cursor = text.length() + relative;
  }

  void insert(String s)
  {
    if (s.indexOf(' ') >= 0 || text.length() + s.length() > LIMIT)
      before_backspace = null;
    text.insert(cursor, s);
    cursor += s.length();
    if (text.length() <= LIMIT)
      return;
    int start = Math.max(0, Math.min(cursor - LIMIT / 2, text.length() - LIMIT));
    int end = start + LIMIT;
    if (end < text.length())
    {
      clipped_end = true;
      if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
      text.setLength(end);
    }
    if (start > 0)
    {
      clipped_start = true;
      initial_context = "";
      if (Character.isLowSurrogate(text.charAt(start))) start++;
      text.delete(0, start);
      cursor -= start;
    }
  }

  boolean remove(int before, int after)
  {
    if (before > cursor || cursor + after > text.length())
      return false;
    if (before == 0 || after != 0)
      before_backspace = null;
    else
    {
      if (before_backspace == null || kept != cursor)
        before_backspace = text.substring(0, cursor);
      kept = cursor - before;
    }
    text.delete(cursor - before, cursor + after);
    cursor -= before;
    return true;
  }

  /** Vertical movement depends on line wrapping on the remote screen. */
  boolean edit(int key)
  {
    if (key != KeyEvent.KEYCODE_DEL)
      before_backspace = null;
    int pos = cursor;
    switch (key)
    {
      case KeyEvent.KEYCODE_DEL:
      case KeyEvent.KEYCODE_DPAD_LEFT:
        if (pos == 0) return false;
        int left = Character.charCount(text.codePointBefore(pos));
        if (key == KeyEvent.KEYCODE_DEL) return remove(left, 0);
        cursor -= left;
        return true;
      case KeyEvent.KEYCODE_FORWARD_DEL:
      case KeyEvent.KEYCODE_DPAD_RIGHT:
        if (pos == text.length()) return false;
        int right = Character.charCount(text.codePointAt(pos));
        if (key == KeyEvent.KEYCODE_FORWARD_DEL) return remove(0, right);
        cursor += right;
        return true;
      case KeyEvent.KEYCODE_MOVE_HOME:
        int start = text.lastIndexOf("\n", pos - 1) + 1;
        if (start == 0 && clipped_start) return false;
        cursor = start;
        return true;
      case KeyEvent.KEYCODE_MOVE_END:
        int end = text.indexOf("\n", pos);
        if (end == -1 && clipped_end) return false;
        cursor = end == -1 ? text.length() : end;
        return true;
      default: return false;
    }
  }

  /** A delayed echo must end inside the removed range. Never restore its
      contents or use its position as the current remote caret. */
  boolean echoes_backspace(CharSequence before, CharSequence after)
  {
    if (before_backspace == null || (after != null && after.length() != 0))
      return false;
    if (before == null || before.length() == 0)
      return true;
    int start = before_backspace.lastIndexOf(before.toString());
    return start >= 0 && start + before.length() > kept;
  }

  boolean agrees(CharSequence before, CharSequence after)
  {
    int n = before == null ? 0 : before.length();
    int m = after == null ? 0 : after.length();
    return n <= cursor && cursor + m <= text.length()
        && (n == 0 || text.substring(cursor - n, cursor).contentEquals(before))
        && (m == 0 || text.substring(cursor, cursor + m).contentEquals(after));
  }
}
