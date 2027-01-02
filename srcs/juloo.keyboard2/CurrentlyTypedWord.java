package juloo.keyboard2;

import android.os.Build.VERSION;
import android.os.Handler;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import java.util.Locale;

/** Keep track of the word being typed. This also tracks whether the selection
    is empty. */
public final class CurrentlyTypedWord
{
  /** Read enough on each side for longer words, including compounds. */
  static final int CONTEXT_LENGTH = 64;

  InputConnection _ic = null;
  Handler _handler;
  Callback _callback;

  /** The currently typed word. */
  StringBuilder _w = new StringBuilder();
  /** At most two completed words in this field. Null disables tracking. */
  String context;
  /** This can be disabled if the editor doesn't support looking at the text
      before the cursor. */
  boolean _enabled = false;
  private boolean _suppress_text;
  /** The current word is empty while the selection is ongoing. */
  boolean _has_selection = false;
  /** Used to avoid concurrent refreshes in [delayed_refresh()]. */
  boolean _refresh_pending = false;
  /** Only keep text that was just typed into a transient editor. */
  boolean _transient_buffer;
  boolean _typed_at_end;

  /** The estimated cursor position in UTF-16 units. Used to avoid expensive IPC
      calls when the typed word can be estimated locally with [typed]. When the
      cursor position gets out of sync, the text before the cursor is queried
      again to the editor. */
  int _cursor;
  /** The cursor position within the current word relative to the end of the
      word in chars. Equal to [0] when the cursor is at the end of the word. */
  int _w_cursor;
  /** Exact suggestion including the space we added, until the next edit. */
  String _spaced_suggestion;
  /** Only this input field's own edits, never a source of learning samples. */
  private RemoteText _remote;

  /** Char after the current word. ['\0'] if it's the end of the input. */
  char _char_after = '\0';

  public CurrentlyTypedWord(Handler h, Callback cb)
  {
    _handler = h;
    _callback = cb;
  }

  public String get()
  {
    // Keep a possible apostrophe for the next keystroke, but never offer
    // to replace a word and its closing quote together.
    if (pending_quote())
      return "";
    return _w.toString();
  }

  private boolean pending_quote()
  {
    return _w.length() > 0 && _w.charAt(_w.length() - 1) == '\'';
  }

  public boolean is_selection_not_empty()
  {
    return _has_selection;
  }

  /** The cursor position relative to the end of the word. */
  public int cursor_relative()
  {
    return _w_cursor;
  }

  /** Whether the current word is followed by the end of the line. */
  public boolean is_eol()
  {
    switch (_char_after)
    {
      case '\0':
      case '\n': return true;
      default: return false;
    }
  }

  public void started(Config conf, InputConnection ic)
  {
    EditorConfig e = conf.editor_config;
    boolean resume = e.restarting_remote_field && _enabled && _remote != null
        && !_has_selection && !_refresh_pending;
    _handler.removeCallbacks(delayed_refresh_run);
    _refresh_pending = false;
    _spaced_suggestion = null;
    _ic = e.should_show_candidates_view ? ic : null;
    _suppress_text = !e.should_show_candidates_view;
    _transient_buffer = e.track_remote_edits;
    _enabled = true;
    _has_selection = e.initial_sel_start != e.initial_sel_end;
    if (resume && !_has_selection && keep_remote_word(e.initial_sel_start))
    {
      read_remote();
      return;
    }
    _cursor = e.initial_sel_start;
    if (_transient_buffer || _has_selection || !e.should_show_candidates_view
        || e.initial_text_before_cursor == null || e.initial_text_after_cursor == null)
      refresh_current_word();
    else
      set_current_word(e.initial_text_before_cursor, e.initial_text_after_cursor);
  }

  public void typed(String s)
  {
    // Read before commit. Otherwise an outstanding cursor refresh can discard
    // the first letters of a new word after RDP clears its input buffer.
    if (_enabled && _refresh_pending && (_transient_buffer || _w.length() == 0))
      refresh_current_word();
    typed(s, false);
  }

  void finished()
  {
    _refresh_pending = false;
    _enabled = false;
    _ic = null;
    _w = new StringBuilder();
    _remote = null;
    _spaced_suggestion = context = null;
  }

  void typed(String s, boolean suggestion_with_space)
  {
    if (!_enabled)
      return;
    _spaced_suggestion = suggestion_with_space ? s : null;
    _has_selection = false;
    _cursor += s.length();
    if (_suppress_text)
      return;
    boolean spaced = _transient_buffer && _w_cursor == 0 && is_eol()
        && (suggestion_with_space || (s.equals(" ") && _w.length() > 0 && !pending_quote()));
    if (s.length() > CONTEXT_LENGTH)
      _remote = null;
    else if (_transient_buffer)
    {
      if (_remote == null && _w.length() <= CONTEXT_LENGTH && is_eol())
        _remote = new RemoteText(_w, _w_cursor, context);
      if (_remote != null)
        _remote.insert(s, suggestion_with_space);
      if (spaced && suggestion_with_space)
        _spaced_suggestion = _w.toString() + s;
    }
    type_chars(s);
    _typed_at_end = _w_cursor == 0 && (_w.length() > 0 || spaced
        || (context != null && !context.isEmpty()));
    callback();
  }

  public void selection_updated(int oldSelStart, int newSelStart, int newSelEnd)
  {
    // Avoid the expensive [refresh_current_word] call when [typed] was called
    // before.
    if (!_enabled)
      return;
    boolean new_has_sel = newSelStart != newSelEnd;
    if (new_has_sel || newSelStart != _cursor)
      _spaced_suggestion = null;
    if (new_has_sel || _has_selection) // Selection was on or is now on.
    {
      _cursor = newSelStart;
      _has_selection = new_has_sel;
      refresh_current_word();
    }
    else if (newSelStart != _cursor)
    {
      if (_remote != null && keep_remote_word(newSelStart))
        return;
      _typed_at_end = false;
      _remote = null;
      // Reuse the cached word only if the editor moved from our known cursor.
      boolean known_start = oldSelStart == _cursor;
      _w_cursor += newSelStart - _cursor;
      _cursor = newSelStart;
      if (!known_start || _w_cursor < -_w.length() || _w_cursor > 0)
        refresh_current_word();
      else if (pending_quote())
      {
        update_boundaries(_w.length() + _w_cursor);
        callback();
      }
    }
  }

  boolean remote_word_at_end()
  {
    return _transient_buffer && _typed_at_end && _w_cursor == 0 && !_has_selection && !_refresh_pending;
  }

  /** The client may only echo the latest suffix, even after accepting a
      suggestion and its space. Check both sides of our local cursor. */
  private boolean keep_remote_word(int position)
  {
    if (_ic == null)
      return false;
    CharSequence after = _ic.getTextAfterCursor(1, 0);
    CharSequence before = _ic.getTextBeforeCursor(CONTEXT_LENGTH + 1, 0);
    int n = before == null ? 0 : before.length();
    boolean split = _cursor >= 0 && _cursor < _remote.cursor;
    boolean unavailable = n == 0 && position != 0 && !split && (before == null || after == null);
    if (unavailable || !_remote.agrees(before, after))
      return _remote.echoes_edit(before, after);
    _cursor = n;
    return true;
  }

  private void read_remote()
  {
    CharSequence text = _remote.text;
    read_word(text, _remote.cursor, text, _remote.cursor);
  }

  /** A submitted line can be followed by new input without an editor restart. */
  void remote_line_ended()
  {
    if (!_enabled || !_transient_buffer)
      return;
    _refresh_pending = _has_selection = false;
    _spaced_suggestion = null;
    _cursor = 0;
    set_current_word(null, null);
  }

  public void event_sent(int code, int meta)
  {
    // Shift alone does not move the cursor. A delayed read could replace
    // the typed prefix with an older or empty remote input buffer.
    if (!_enabled || code == KeyEvent.KEYCODE_SHIFT_LEFT || code == KeyEvent.KEYCODE_SHIFT_RIGHT)
      return;
    _spaced_suggestion = null;
    if (code == KeyEvent.KEYCODE_ENTER && _transient_buffer)
    {
      remote_line_ended();
      return;
    }
    if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)
    {
      // Only the editor knows its rendered lines, even in a local text field.
      set_current_word(null, null);
      delayed_refresh();
      return;
    }
    if (_remote != null && meta == 0 && !_has_selection)
    {
      int old = _remote.cursor;
      if (_remote.edit(code))
      {
        _cursor = Math.max(0, _cursor + _remote.cursor - old);
        read_remote();
        if (code != KeyEvent.KEYCODE_DEL && code != KeyEvent.KEYCODE_FORWARD_DEL)
          delayed_refresh();
        return;
      }
    }
    _remote = null;
    _typed_at_end = false;
    if (code == KeyEvent.KEYCODE_DEL && meta == 0 && _w.length() + _w_cursor > 0)
      remove_surrounding_text(1, 0);
    else
      delayed_refresh();
  }

  public void remove_surrounding_text(int remove_before, int remove_after)
  {
    if (!_enabled)
      return;
    _spaced_suggestion = null;
    if (_remote != null && !_remote.remove(remove_before, remove_after))
      _remote = null;
    int len = _w.length();
    int c = len + _w_cursor;
    if (context != null && remove_before > c)
      context = "";
    int end = Math.min(c + remove_after, len);
    _w.delete(Math.max(c - remove_before, 0), end);
    // A remote word can span more than one local input buffer.
    _cursor -= remove_before;
    if (_transient_buffer && _cursor < 0)
      _cursor = 0;
    // Only the part of the suffix that survived is still after the cursor.
    _w_cursor = end - len;
    update_boundaries(_w.length() + _w_cursor);
    callback();
  }

  /** Editor callbacks can arrive late. Verify the text and selection before
      deleting even a single character. */
  boolean has_suggestion_space(InputConnection conn)
  {
    String expected = _spaced_suggestion;
    if (expected == null || conn != _ic || _has_selection)
      return false;
    if (VERSION.SDK_INT >= 31)
    {
      SurroundingText st = conn.getSurroundingText(expected.length(), 0, 0);
      if (st != null)
      {
        int cursor = st.getSelectionStart();
        return cursor == st.getSelectionEnd() && cursor >= expected.length()
            && (st.getOffset() < 0 || st.getOffset() + cursor == _cursor)
            && TextUtils.regionMatches(st.getText(), cursor - expected.length(),
                expected, 0, expected.length());
      }
    }
    CharSequence before = conn.getTextBeforeCursor(expected.length(), 0);
    return before != null && expected.contentEquals(before)
        && TextUtils.isEmpty(conn.getSelectedText(0));
  }

  void callback()
  {
    _callback.currently_typed_word(get());
  }

  void type_chars(CharSequence s, int start, int end)
  {
    int pos = _w.length() + _w_cursor;
    _w.insert(pos, s, start, end);
    update_boundaries(pos);
  }

  void type_chars(CharSequence s)
  {
    type_chars(s, 0, s.length());
  }

  /** Reuse the word boundaries used for suggestions, including committed
      completions and text restored by a cursor move. */
  private void remember(int start, int end, int separator)
  {
    if ((separator != ' ' && separator != '\t') || end - start > 32)
    {
      context = "";
      return;
    }
    String word = _w.substring(start, end);
    if (word.isEmpty())
      return;
    String previous = context.substring(context.indexOf(' ') + 1);
    context = (previous.isEmpty() ? "" : previous + " ") + word.toLowerCase(Locale.GERMAN);
  }

  /** Join letters across the cursor, including hyphens in German compounds. */
  private void update_boundaries(int pos)
  {
    int cursor = _w.length() + _w_cursor;
    // Recheck a pending joiner when its right neighbour changes.
    if (pos > 0 && is_joiner(_w.charAt(pos - 1)))
      pos--;
    int word_start = 0;
    for (int i = pos; i < _w.length();)
    {
      int c = _w.codePointAt(i);
      int next = i + Character.charCount(c);
      if (!is_word_char(i, c))
      {
        if (i >= cursor)
        {
          _char_after = _w.charAt(i);
          _w.setLength(i);
          break;
        }
        // A cursor inside a surrogate pair must not leave half a separator
        // in the replacement range.
        if (next > cursor)
          next = cursor;
        if (context != null)
          remember(word_start, i, c);
        word_start = next;
      }
      i = next;
    }
    _w_cursor = cursor - _w.length();
    _w.delete(0, word_start);
  }

  private boolean is_joiner(int c)
  {
    return c == '\'' || (c == '-' && context != null);
  }

  /** Keep a joiner between letters, or pending at the typing position. */
  private boolean is_word_char(int i, int c)
  {
    if (!is_joiner(c))
      return is_word_char(c);
    return i > 0 && Character.isLetter(_w.codePointBefore(i))
        && (i + 1 == _w.length() ? _w_cursor == 0 : Character.isLetter(_w.codePointAt(i + 1)));
  }

  /** Refresh the current word by immediately querying the editor. */
  void refresh_current_word()
  {
    Logs.debug("Refresh current word");
    boolean check_move = _refresh_pending && _remote != null && !_has_selection;
    _refresh_pending = false;
    if (check_move && keep_remote_word(0))
      return;
    if (_has_selection || _ic == null)
    {
      set_current_word(null, null);
      return;
    }
    if (VERSION.SDK_INT >= 31)
    {
      SurroundingText st = _ic.getSurroundingText(CONTEXT_LENGTH, CONTEXT_LENGTH, 0);
      if (st != null)
      {
        int sel = st.getSelectionStart();
        if (sel != st.getSelectionEnd())
          set_current_word(null, null);
        else
          set_current_word(st.getText(), sel, st.getText(), sel);
        return;
      }
    }
    set_current_word(_ic.getTextBeforeCursor(CONTEXT_LENGTH, 0),
        _ic.getTextAfterCursor(CONTEXT_LENGTH, 0));
  }

  /** [before] and [after] can be null. */
  void set_current_word(CharSequence before, CharSequence after)
  {
    set_current_word(before, (before == null) ? 0 : before.length(), after, 0);
  }

  void set_current_word(CharSequence before, int before_len, CharSequence after, int after_start)
  {
    _remote = null;
    read_word(before, before_len, after, after_start);
  }

  private void read_word(CharSequence before, int before_len, CharSequence after, int after_start)
  {
    if (context != null)
      context = _remote != null && _remote.initial_context != null ? _remote.initial_context : "";
    _typed_at_end = false;
    _w.setLength(0);
    _w_cursor = 0;
    _char_after = '\0';
    if (before != null)
    {
      if (after != null)
      {
        _w.append(after, after_start, after.length());
        _w_cursor = -_w.length();
      }
      type_chars(before, 0, before_len);
      _typed_at_end = _remote != null && _w_cursor == 0 && _w.length() > 0;
    }
    callback();
  }

  /** Wait some time to let the editor finishes reacting to changes and call
      [refresh_current_word]. */
  void delayed_refresh()
  {
    if (_handler == null)
      return;
    if (_refresh_pending)
      _handler.removeCallbacks(delayed_refresh_run);
    _refresh_pending = true;
    _handler.postDelayed(delayed_refresh_run, 50);
  }

  Runnable delayed_refresh_run = new Runnable()
  {
    public void run()
    {
      if (_refresh_pending)
        refresh_current_word();
    }
  };

  /** Word characters independent of language and neighbouring letters. */
  public static boolean is_word_char(int c)
  {
    return Character.isLetterOrDigit(c) || (c == '\'');
  }

  public static interface Callback
  {
    public void currently_typed_word(String word);
  }
}
