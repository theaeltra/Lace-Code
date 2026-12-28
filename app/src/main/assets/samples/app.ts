import { readFile } from "node:fs/promises";

interface User {
  readonly id: number;
  name: string;
  email?: string;
}

type Result<T> = { ok: true; value: T } | { ok: false; error: Error };

const EMAIL = /^[^@\s]+@[^@\s]+$/i;

export async function load(path: string): Promise<Result<User[]>> {
  try {
    const users = JSON.parse(await readFile(path, "utf8")) as User[];
    return { ok: true, value: users.filter((user) => EMAIL.test(user.email ?? "")) };
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error : new Error(`${error}`) };
  }
}

class Greeter {
  #count = 0;

  constructor(private readonly prefix: string) {}

  greet(user: User): string {
    this.#count += 1;
    return `${this.prefix}, ${user.name}! (${this.#count})\n`;
  }
}

console.log(new Greeter("Halo").greet({ id: 1, name: "Budi" }));
