# 태블릿 메뉴판 사진·영상 넣는 곳

이 폴더의 파일은 포스기 '서빙 표시' 앱 안에 함께 들어가고, 태블릿에서 `/tablet-assets/파일이름` 으로 보입니다.

| 넣을 파일 | 이름 (영문만) | 쓰는 곳 |
|---|---|---|
| 메뉴 사진 (정사각형 1:1, 500×500 이상) | `chodang.jpg`, `jjamppong.jpg` … (`tablet-menu.json` 의 메뉴 `id` + `.jpg`) | `tablet-menu.json` 의 그 메뉴 `"img": "/tablet-assets/chodang.jpg"` |
| 매실청 디스펜서 시연 GIF | `maesil.gif` | `tablet-menu.json` → `texts.maesilMedia`: `"/tablet-assets/maesil.gif"` |

- 파일 이름은 영문·숫자·`-`·`_` 만 씁니다.
- 사진을 바꾸면 서빙 표시 앱을 새로 빌드·설치해야 반영됩니다(앱 안에 들어가기 때문). 사진이 없으면 태블릿은 깔끔한 기본 그림을 보여 줍니다.
