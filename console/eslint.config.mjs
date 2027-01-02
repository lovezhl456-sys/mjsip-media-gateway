import globals from 'globals'

export default [{
  files: ['**/*.js', '**/*.mjs'],
  languageOptions: {ecmaVersion: 2024, sourceType: 'module', globals: globals.browser},
  rules: {
    'no-undef': 'error', 'no-unreachable': 'error', 'no-constant-binary-expression': 'error',
    'no-dupe-keys': 'error', 'no-func-assign': 'error', 'no-redeclare': 'error',
    'no-duplicate-imports': 'error', 'no-fallthrough': 'error', 'no-unsafe-finally': 'error',
    'no-async-promise-executor': 'error', 'no-import-assign': 'error',
    'valid-typeof': 'error', 'no-debugger': 'error', 'no-unused-vars': ['error', {args: 'none', caughtErrors: 'none'}],
    'no-mixed-spaces-and-tabs': 'error', 'no-trailing-spaces': 'error'
  }
}, {
  files: ['tests/**/*.mjs', 'tools/**/*.mjs', 'eslint.config.mjs'],
  languageOptions: {globals: globals.node}
}, {
  // 由播放器测试自己的页面脚本定义，仅在 page.evaluate 内使用。
  files: ['tests/player-browser.mjs'],
  languageOptions: {globals: {events:'readonly', contexts:'readonly', gains:'readonly',
    api:'readonly', box:'readonly', mount:'readonly'}}
}]
