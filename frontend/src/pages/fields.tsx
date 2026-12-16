import { Input } from 'antd';

export function PasswordField({ name, label, hint }: { name: string; label: string; hint?: boolean }) {
  return (
    <div className="field">
      <label htmlFor={name}>{label}</label>
      <Input.Password id={name} name={name} size="large" required
        autoComplete={name === 'password' ? 'current-password' : 'new-password'}
        aria-describedby={hint ? 'password-rule' : undefined} />
      {hint && <small id="password-rule">15–128 个字符，空格也会保留。</small>}
    </div>
  );
}

export function AccountFields({ create = false }: { create?: boolean }) {
  return (
    <>
      <div className="field">
        <label htmlFor="username">登录名</label>
        <Input name="username" id="username" size="large" required
          spellCheck={false} autoCapitalize="none" autoComplete={create ? 'off' : 'username'}
          aria-describedby={create ? 'name-rule' : undefined} />
        {create && <small id="name-rule">3–32 位英文字母、数字、下划线或短横线，统一转为小写。</small>}
      </div>
      {create ? <PasswordField name="initialPassword" label="临时密码" hint />
        : <PasswordField name="password" label="密码" />}
    </>
  );
}
