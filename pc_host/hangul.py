"""
한글 낱자(ㅎ,ㅏ,ㄴ…) → 음절(한) 조합기.

폰 자판이 글자를 하나 칠 때마다 입력창을 비워서 자모가 하나씩 따로 도착한다.
PC 에서는 IME 없이 유니코드를 직접 입력하므로, 직전에 친 글자를 지우고(백스페이스)
조합된 글자로 다시 치는 방식으로 "ㅎ"→"하"→"한" 을 만든다.
"""

CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
JONG = ["", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ", "ㄼ", "ㄽ",
        "ㄾ", "ㄿ", "ㅀ", "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ",
        "ㅍ", "ㅎ"]

# 겹모음 / 겹받침 결합표
_JUNG_PAIR = {("ㅗ", "ㅏ"): "ㅘ", ("ㅗ", "ㅐ"): "ㅙ", ("ㅗ", "ㅣ"): "ㅚ",
              ("ㅜ", "ㅓ"): "ㅝ", ("ㅜ", "ㅔ"): "ㅞ", ("ㅜ", "ㅣ"): "ㅟ",
              ("ㅡ", "ㅣ"): "ㅢ"}
_JONG_PAIR = {("ㄱ", "ㅅ"): "ㄳ", ("ㄴ", "ㅈ"): "ㄵ", ("ㄴ", "ㅎ"): "ㄶ",
              ("ㄹ", "ㄱ"): "ㄺ", ("ㄹ", "ㅁ"): "ㄻ", ("ㄹ", "ㅂ"): "ㄼ",
              ("ㄹ", "ㅅ"): "ㄽ", ("ㄹ", "ㅌ"): "ㄾ", ("ㄹ", "ㅍ"): "ㄿ",
              ("ㄹ", "ㅎ"): "ㅀ", ("ㅂ", "ㅅ"): "ㅄ"}
_JUNG_SPLIT = {v: k for k, v in _JUNG_PAIR.items()}
_JONG_SPLIT = {v: k for k, v in _JONG_PAIR.items()}


def _is_vowel(c):
    return c in JUNG


def _is_cons(c):
    return c in CHO or c in JONG[1:]


def _syllable(cho, jung, jong=""):
    return chr(0xAC00 + (CHO.index(cho) * 21 + JUNG.index(jung)) * 28 + JONG.index(jong))


class HangulComposer:
    """type_fn(str) 로 글자를 치고 back_fn() 으로 백스페이스를 누른다."""

    def __init__(self, type_fn, back_fn):
        self._type = type_fn
        self._back = back_fn
        self.reset()

    def reset(self):
        # 마지막으로 친 글자의 구성. 비어 있으면 조합 중이 아님.
        self.cho = None
        self.jung = None
        self.jong = ""
        self.active = False

    def _show(self):
        """현재 상태를 한 글자로 만든 문자열."""
        if self.cho and self.jung:
            return _syllable(self.cho, self.jung, self.jong)
        return self.cho or self.jung or ""

    def _replace(self):
        self._back()
        self._type(self._show())

    def _new(self, cho=None, jung=None):
        self.cho, self.jung, self.jong, self.active = cho, jung, "", True
        self._type(self._show())

    def feed(self, ch):
        """글자 하나 입력. 한글 자모가 아니면 조합을 끝내고 그대로 친다."""
        if not self.active and not (_is_vowel(ch) or _is_cons(ch)):
            self._type(ch)
            return
        if _is_vowel(ch):
            self._feed_vowel(ch)
        elif _is_cons(ch):
            self._feed_cons(ch)
        else:
            self.reset()
            self._type(ch)

    def _feed_vowel(self, v):
        if not self.active:
            return self._new(jung=v)
        if self.cho and not self.jung:                      # 자음만 → 음절
            self.jung = v
            return self._replace()
        if self.jung and not self.jong:                     # 모음 뒤 모음 → 겹모음 또는 새 글자
            comb = _JUNG_PAIR.get((self.jung, v))
            if comb:
                self.jung = comb
                return self._replace()
            return self._new(jung=v)
        if self.cho and self.jung and self.jong:            # 받침이 다음 글자 초성으로 이동
            if self.jong in _JONG_SPLIT:
                keep, move = _JONG_SPLIT[self.jong]
                self.jong = keep
            else:
                move, self.jong = self.jong, ""
            self._replace()
            return self._new(cho=move, jung=v)
        self._new(jung=v)

    def _feed_cons(self, c):
        if self.active and self.cho and self.jung:
            if not self.jong:
                if c in JONG[1:]:                           # 받침으로 붙임
                    self.jong = c
                    return self._replace()
            else:
                comb = _JONG_PAIR.get((self.jong, c))
                if comb:
                    self.jong = comb
                    return self._replace()
        if c in CHO:
            return self._new(cho=c)
        self.reset()                                        # 초성이 될 수 없는 겹자음은 그대로
        self._type(c)

    def backspace(self):
        """조합 중이면 자모 단위로 되돌리고, 아니면 일반 백스페이스."""
        if not self.active:
            return self._back()
        if self.cho and self.jung and self.jong:
            self.jong = _JONG_SPLIT[self.jong][0] if self.jong in _JONG_SPLIT else ""
            return self._replace()
        if self.cho and self.jung:
            if self.jung in _JUNG_SPLIT:
                self.jung = _JUNG_SPLIT[self.jung][0]
            else:
                self.jung = None
            return self._replace()
        self._back()                                        # 자모 하나짜리 글자 삭제
        self.reset()
